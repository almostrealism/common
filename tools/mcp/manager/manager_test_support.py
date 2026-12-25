"""Shared fixtures for the ar-manager tool tests.

Imports the server under test and grants request scopes. Deliberately not
named test_*.py: it holds no tests and must not be collected as a module of
them, only imported by the modules that do.

Each tool is tested by mocking the underlying HTTP calls (_controller_get,
_controller_post, _github_request, _get_memory_client) so no running
controller, GitHub, or ar-memory server is required.
"""

import importlib
import json
import os
import subprocess
import sys
import unittest
from unittest import mock
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError, URLError

# Ensure the manager package is importable
_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

_COMMON_DIR = os.path.join(os.path.dirname(_MANAGER_DIR), "common")
if _COMMON_DIR not in sys.path:
    sys.path.insert(0, _COMMON_DIR)

from inference import Synthesis  # noqa: E402

# Suppress startup prints during import
with patch.dict(os.environ, {"AR_CONTROLLER_URL": "http://test:7780"}):
    import server


# A justification long enough to clear workstream_register's
# MIN_JUSTIFICATION_LENGTH gate. Tests that exercise other behaviour pass this
# so the call reaches the controller instead of being refused for want of one.
NEW_PROJECT_JUSTIFICATION = (
    "a new standalone project spanning many days; no existing workstream "
    "on this repository is its home"
)


def dispatch_tool(tool_name, /, **arguments):
    """Call an ar-manager tool in this process with the arguments a client would send.

    The arguments are split by ``server.mcp.bind_arguments``, the decision the
    MCP boundary makes for every call: the handler receives only the declared
    ones, and the undeclared names are reported under ``ignored_arguments``.
    The handler then runs here rather than in the isolated handler process a
    served call uses, so the patches a test applies to this process reach it.

    Args:
        tool_name: The tool name. Positional-only, so a tool argument may
            itself be called ``name``.
        **arguments: The arguments a client would send.

    Returns:
        The tool's result dict, with ``ignored_arguments`` added when any
        argument was undeclared.
    """
    from schema_bound import IGNORED_ARGUMENTS_KEY
    kept, ignored = server.mcp.bind_arguments(tool_name, arguments)
    result = server.mcp.handler(tool_name)(**kept)
    if ignored:
        result = {**result, IGNORED_ARGUMENTS_KEY: ignored}
    return result


def _grant_all_scopes():
    """Grant all scopes for the current request context."""
    server._set_scopes(
        [
            "read",
            "write",
            "submit",
            "pipeline",
            "github",
            "memory-read",
            "memory-write",
        ],
        label="test",
    )


def _grant_scopes(*scopes):
    """Grant specific scopes for the current request context."""
    server._set_scopes(list(scopes), label="test")


def neutralize_submit_collision_guard(test_case):
    """Turn off the submit-time collision guard for a TestCase.

    ``workstream_submit_task`` now runs ``_detect_submit_collision`` before it
    reaches ``_controller_post``, reading the workstream's active/pending jobs
    and the branch's open-PR labels. A test that resolves a workstream (or
    mocks ``_controller_get`` with a blanket list) and expects the submission
    to reach the controller would otherwise be refused, or make real network
    calls for reads it never set up. Patching the detector to return ``None``
    (no collision) restores the pre-guard behaviour so such tests keep
    exercising what they were written for. The dedicated collision tests in
    ``test_workstream_submit_collision.py`` leave the guard in place.

    Call from ``setUp``; the patch is stopped automatically on teardown.

    Args:
        test_case: The ``unittest.TestCase`` whose cleanup registers the stop.
    """
    import workstream_submit_tools
    patcher = mock.patch.object(
        workstream_submit_tools, "_detect_submit_collision", return_value=None)
    patcher.start()
    test_case.addCleanup(patcher.stop)


def _clear_scopes():
    """Clear the request scope context (an unauthenticated request)."""
    server._request_scopes.set(None)
    server._request_token_label.set(None)
    if hasattr(server._thread_local, "scopes"):
        del server._thread_local.scopes
    if hasattr(server._thread_local, "token_label"):
        del server._thread_local.token_label


# -----------------------------------------------------------------------
# Tier 1: Universal tools
# -----------------------------------------------------------------------


# -----------------------------------------------------------------------
# Workspace scope enforcement
# -----------------------------------------------------------------------


def _set_workspaces(*workspace_ids):
    """Mark the current request as scoped to the given workspace IDs."""
    server._set_workspace_scopes(list(workspace_ids) if workspace_ids else None)


def _clear_workspaces():
    server._request_workspace_scopes.set(None)
    if hasattr(server._thread_local, "workspace_scopes"):
        del server._thread_local.workspace_scopes


def _reset_workspace_cache():
    server._workspace_map_cache["map"] = None
    server._workspace_map_cache["fetched"] = 0.0


def _review_threads(*resolved):
    """A GraphQL reviewThreads answer with one thread per ``resolved`` flag."""
    return {"data": {"repository": {"pullRequest": {"reviewThreads": {
        "pageInfo": {"hasNextPage": False, "endCursor": None},
        "nodes": [{"isResolved": flag} for flag in resolved]}}}}}


def _no_review_threads(test):
    """Answer every GraphQL request with no review threads for the rest of
    ``test``, so a tool deriving ``merge_readiness`` never reaches GitHub."""
    patcher = patch.object(server, "_github_graphql_request",
                           return_value=_review_threads())
    patcher.start()
    test.addCleanup(patcher.stop)
