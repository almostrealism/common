#!/usr/bin/env python3
"""
AR Manager MCP Server

Internet-facing MCP endpoint for managing FlowTree workstreams, submitting
coding tasks, triggering project workflows, and accessing agent memories.
Designed for naive clients (Claude mobile, other AI agents) that have no
repo checkout or CLAUDE.md context.

Architecture:
    - Tier 1 tools (universal): Delegate to FlowTree controller REST API
    - Tier 2 tools (pipeline): Call GitHub API directly for workflow dispatch
      and file commits
    - Tier 3 tools (memory): Access ar-memory HTTP service with LLM synthesis

Configuration via environment variables:
    AR_CONTROLLER_URL       - FlowTree controller base URL
                              (default: http://localhost:7780)
    AR_MANAGER_TOKEN_FILE   - Path to bearer token config file
                              (default: ~/.config/ar/manager-tokens.json)
    AR_MANAGER_TOKENS       - JSON string of token config (overrides file)
    AR_MEMORY_URL           - ar-memory HTTP server URL (auto-discovered if not set)
    AR_MEMORY_REFORMULATED  - "1" to show reformulated memory text by default
                              (beta; off by default, originals are shown)
    MCP_TRANSPORT           - Transport: http (default) or sse. stdio is
                              refused; ar-manager runs only as an authenticated
                              HTTP server (no tokenless / stdio mode).
    MCP_PORT                - Port for http/sse transport (default: 8010)

GitHub authentication: ar-manager never holds a GitHub token itself. Every
GitHub API call routes through the FlowTree controller's ``/api/github/proxy``
endpoint, which resolves the per-org PAT from ``workstreams.yaml``. The
controller is reachable only on the private network and trusts ar-manager's
assertion of which org to use; ar-manager enforces the security model by
verifying the caller's ar-manager token is authorised for that org before
forwarding the request.
"""

import base64
import binascii
import contextvars
import hmac
import json
import logging
import os
import re
import sys
import tempfile
import threading
import time
from datetime import datetime, timezone
from typing import Optional
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

# Launched as a script (Dockerfile ENTRYPOINT, start.sh) this file is the
# module `__main__`, while the tool modules at the bottom reach back for it as
# `server`. Without the alias Python runs the file a second time under that
# name and those modules decorate the second copy's FastMCP instance.
if __name__ == "__main__":
    sys.modules["server"] = sys.modules["__main__"]

# ---------------------------------------------------------------------------
# Configuration — see config.py for all constants and environment-variable reads
# ---------------------------------------------------------------------------

from config import (
    CONTROLLER_URL,
    TOKEN_FILE,
    RATE_LIMIT,
    SHARED_SECRET,
    MAX_PROMPT_LEN,
    MAX_CONTENT_LEN,
    MAX_SHORT_STRING_LEN,
    MAX_ALERT_TEXT_LEN,
    WORKSPACE_CACHE_TTL,
    _SENSITIVE_PATH_PREFIXES,
    audit_log,
)

# ---------------------------------------------------------------------------
# Shared libraries (memory + inference)
# ---------------------------------------------------------------------------

_COMMON_DIR = os.path.join(os.path.dirname(__file__), "..", "common")
if _COMMON_DIR not in sys.path:
    sys.path.insert(0, _COMMON_DIR)

# Memory entries store the author's text and the Consultant's rewrite of it
# in one row; memory_text resolves which one a response shows. It has no
# heavy dependencies, so it is imported eagerly unlike the memory/LLM clients.
from memory_text import prefers_reformulated, present, projected

_memory_client = None
_memory_init_failed = False
_llm_backend = None
_docs_retriever = None
_docs_init_failed = False
_init_lock = threading.Lock()


def _get_memory_client():
    """Lazy-initialize the MemoryHTTPClient with graceful degradation."""
    global _memory_client, _memory_init_failed
    if _memory_client is not None:
        return _memory_client
    if _memory_init_failed:
        return None
    with _init_lock:
        if _memory_client is not None:
            return _memory_client
        if _memory_init_failed:
            return None
        try:
            from memory_http_client import MemoryHTTPClient
            _memory_client = MemoryHTTPClient()
            print(f"ar-manager: Connected to ar-memory at {_memory_client.base_url}",
                  file=sys.stderr)
            return _memory_client
        except (ConnectionError, ImportError) as e:
            print(f"ar-manager: ar-memory not available: {e}. Memory tools disabled.",
                  file=sys.stderr)
            _memory_init_failed = True
            return None


def _get_docs():
    """Lazy-initialize the documentation retriever.

    The corpus is baked into the container image (see ``AR_DOCS_DIR`` in the
    Dockerfile). When it is absent — a source checkout without docs, or an
    older image — retrieval is skipped rather than failed: documentation
    grounding enriches a memory answer, it is not what the caller asked for.
    """
    global _docs_retriever, _docs_init_failed
    if _docs_retriever is not None:
        return _docs_retriever
    if _docs_init_failed:
        return None
    with _init_lock:
        if _docs_retriever is not None:
            return _docs_retriever
        if _docs_init_failed:
            return None
        try:
            from docs_retriever import DocsRetriever
            retriever = DocsRetriever()
            if not retriever.docs_dir.is_dir():
                raise FileNotFoundError(f"no docs corpus at {retriever.docs_dir}")
            _docs_retriever = retriever
            print(f"ar-manager: docs corpus at {retriever.docs_dir}",
                  file=sys.stderr)
            return _docs_retriever
        except (ImportError, OSError) as e:
            print(f"ar-manager: documentation retrieval unavailable: {e}",
                  file=sys.stderr)
            _docs_init_failed = True
            return None


def _get_llm():
    """Lazy-initialize the LLM inference backend."""
    global _llm_backend
    if _llm_backend is not None:
        return _llm_backend
    with _init_lock:
        if _llm_backend is not None:
            return _llm_backend
        try:
            from inference import create_backend
            _llm_backend = create_backend()
            print(f"ar-manager: LLM backend: {_llm_backend.name}", file=sys.stderr)
            return _llm_backend
        except ImportError as e:
            print(f"ar-manager: LLM inference not available: {e}", file=sys.stderr)
            return None


# Log startup configuration to stderr for diagnostics
print(f"ar-manager: AR_CONTROLLER_URL={CONTROLLER_URL}", file=sys.stderr)
print(f"ar-manager: AR_MANAGER_SHARED_SECRET={'<set>' if SHARED_SECRET else '<not set>'}",
      file=sys.stderr)

# ---------------------------------------------------------------------------
# Authentication, scoping, and ASGI middleware — see auth.py
# ---------------------------------------------------------------------------

from auth import (
    _request_scopes,
    _request_token_label,
    _request_workstream_id,
    _request_job_id,
    _request_workspace_scopes,
    _thread_local,
    _get_scopes,
    _get_token_label,
    _set_scopes,
    _get_workspace_scopes,
    _set_workspace_scopes,
    _is_workspace_allowed,
    _require_workspace,
    _decode_current_request_token_full,
    _decode_current_request_token,
    _get_token_workstream_id,
    _get_token_job_id,
    _set_token_context,
    _validate_temp_token,
    _mint_temp_token,
    _require_scope,
    _require_person,
    _audit,
    _check_length,
    _check_short_strings,
    _load_tokens,
    BearerAuthMiddleware,
    RateLimitMiddleware,
    HealthMiddleware,
)

# ---------------------------------------------------------------------------
# Controller and tracker HTTP helpers — see controller_client.py / tracker_client.py
# ---------------------------------------------------------------------------

from controller_client import _controller_get, _controller_post
from tracker_client import (
    _tracker_headers,
    _tracker_get,
    _tracker_post,
    _tracker_put,
    _tracker_delete,
)


# ---------------------------------------------------------------------------
# Workspace scope resolution — see workspace_map.py
# ---------------------------------------------------------------------------

from workspace_map import (
    _workspace_map_cache,
    _workspace_map_lock,
    _build_maps_from_workstreams,
    _refresh_workspace_map,
    _get_cached_maps,
    _workspace_for_workstream,
    _is_multi_workspace_mode,
    _workspaces_for_org,
    _require_org_in_scope,
    _require_repo_in_scope,
    _require_workstream_in_scope,
    _dispatch_capable_cache,
    _dispatch_capable_lock,
    _refresh_dispatch_capable_ids,
    _get_dispatch_capable_ids,
    _require_dispatch_capable,
    _fetch_workstream_entries,
    _tracker_capability_cache,
    _refresh_tracker_capabilities,
    _get_tracker_capabilities,
    _canonical_tracker_capability,
    _is_tracker_planner,
    _tracker_workspace_limit,
    _require_tracker_record_in_scope,
    TRACKER_PLANNER,
    _filter_workstreams_by_scope,
    _pipeline_error,
    _find_workstream,
    _find_workstream_by_branch,
    _archived_workstream_error,
    _archived_branch_error,
)

# ---------------------------------------------------------------------------
# GitHub API helpers — delegated to github_api.py to reduce file size
# ---------------------------------------------------------------------------

import github_api  # noqa: E402
from prompt_linting import (  # noqa: E402
    _COMMIT_LINTER_MIN_LEN,
    _COMMIT_READ_CONTEXT,
    _COMMIT_SEQUENCING_PATTERNS,
    _lint_prompt_for_commit_sequencing, _lint_prompt_for_pr_instructions,
)
from execution_limits import (  # noqa: E402
    POST_COMPLETION_MAX_TIMEOUT_SECONDS,
    post_completion_gate_violations,
    validate_post_completion_command,
    validate_post_completion_timeout,
)
from prompt_test_lint import lint_prompt_for_broad_test_instructions  # noqa: E402
import repo_config  # noqa: E402

# Re-export so existing call sites (pipeline tools, memory tools, tests) work unchanged.
_github_request = github_api._github_request
_github_graphql_request = github_api._github_graphql_request
_set_github_org = github_api._set_github_org
_extract_owner_repo = github_api._extract_owner_repo
_current_github_org = github_api._current_github_org
_resolve_github_repo = github_api._resolve_github_repo

# Now that _find_workstream is defined, configure the GitHub API module.
# ar-manager deliberately does not hold a GitHub token; all requests route
# through the controller's proxy, which resolves the per-org PAT from
# workstreams.yaml.
github_api.configure(
    controller_url=CONTROLLER_URL,
    find_workstream=_find_workstream,
    get_token_workstream_id=_get_token_workstream_id,
)


# ---------------------------------------------------------------------------
# MCP server and tool definitions
# TODO(review): server.py is 5578 lines — still well above the 1500-line soft limit after
# the prior session's extraction of auth/config/controller_client/tracker_client/workspace_map.
# Next extraction targets: github_tools.py (~900 lines), tracker_tools.py (~300 lines),
# workstream_tools.py (~600 lines), memory_tools.py (~300 lines). KEY CONSTRAINT:
# McpToolDiscoveryTest.java scans server.py for @mcp.tool() — the scanner must be updated
# (or taught to scan multiple files) before tool functions can move. See review-followup
# memory workstream:98600d20-225d-488c-ad3b-cfa4a1e547aa for the full analysis.
# ---------------------------------------------------------------------------

from mcp.server.fastmcp import FastMCP

mcp = FastMCP("ar-manager")


# -- Tier 1: Universal tools -----------------------------------------------

@mcp.tool()
def controller_health() -> dict:
    """Check whether the FlowTree controller is alive and responding.

    Use this as a first step to verify connectivity before calling
    other tools. No authentication scope required.

    The response includes a ``server_time`` field containing the
    controller's current UTC time in ISO-8601 format
    (e.g. ``"2026-05-11T18:23:45.123456789Z"``). This is useful for
    verifying which deployment is running and for diagnosing clock
    drift between the controller host and other systems.

    Returns:
        Dictionary with controller status, version info, and
        ``server_time`` (ISO-8601 UTC timestamp from the controller).
    """
    _require_scope("read")
    _audit("controller_health")
    result = _controller_get("/api/health")
    result["next_steps"] = [
        "Use workstream_list to see available workstreams",
    ]
    return result


@mcp.tool()
def agent_options() -> dict:
    """Return available agent runners, phases, models, the default runner, and connected nodes.

    Queries the controller's ``/api/agents`` endpoint and returns the
    complete set of options needed to configure per-workstream or per-job
    runner selection, plus the connected nodes and the labels and busy
    state each last reported.

    Use this tool before calling ``workstream_register``,
    ``workstream_update_config``, or ``workstream_submit_task`` with
    ``runners`` or ``default_runner`` parameters to discover valid runner
    names and phase wire names. Use the ``nodes`` list to see where a job
    with given ``requiredLabels`` would land, and whether a node that
    matches is currently busy (which is why a matching job may be waiting).

    Returns:
        Dictionary with:
        - ``ok``: ``True`` on a successful read.
        - ``runners``: list of runner objects, each with ``name`` and
          ``capabilities`` (boolean flags + ``supportedModels`` list).
        - ``phases``: list of phase objects, each with ``name`` (the phase
          wire identifier) and ``description``. The ``name`` values are
          the valid keys for the ``runners`` JSON object accepted by
          submit/register/update tools.
        - ``models``: list of accepted model identifiers (aliases and full
          IDs) that may be passed as the ``model`` parameter.
        - ``defaultRunner``: the built-in fallback runner name (``"claude"``).
        - ``nodes``: list of connected-node objects, each with ``address``,
          ``busy`` (``true``/``false``, or ``null`` when the node runs a
          build that does not report it — unknown, not idle), and
          ``labels`` (an object of label key/value pairs such as
          ``{"platform": "linux", "hostname": "halo"}``, or ``null`` when
          unknown). An empty ``labels`` object means the node reported no
          labels, distinct from ``null``.
    """
    _require_scope("read")
    _audit("agent_options")
    return _controller_get("/api/agents")


@mcp.tool()
def controller_update_config(
    accept_automated_jobs: str = "",
) -> dict:
    """Get or update the FlowTree controller's runtime configuration.

    Currently supports toggling whether automated job submissions (e.g.,
    from CI pipelines) are accepted. When automated jobs are disabled,
    submissions with ``automated: true`` in the payload are rejected.
    This prevents infinite loops where CI submits work to an agent which
    then triggers CI again.

    Call with no arguments to read the current setting. Provide
    ``accept_automated_jobs`` to change it.

    Args:
        accept_automated_jobs: Set to ``true`` to accept automated job
            submissions (the default) or ``false`` to reject them.
            Leave empty to read the current setting.

    Returns:
        Dictionary with the current ``acceptAutomatedJobs`` setting.
    """
    _require_scope("write")
    _require_person("controller_update_config", "it changes whether the"
                    " controller accepts automated jobs for every workspace.")
    # Global controller config is superadmin-only: workspace-scoped tokens
    # cannot flip this switch because its effect is global across workspaces.
    if _get_workspace_scopes():
        raise PermissionError(
            "controller_update_config requires an unscoped (superadmin) token"
        )
    _audit("controller_update_config", accept_automated_jobs=accept_automated_jobs)

    if accept_automated_jobs:
        accept = accept_automated_jobs.lower() == "true"
        result = _controller_post(
            "/api/config/accept-automated-jobs",
            {"accept": accept},
        )
    else:
        result = _controller_get("/api/config/accept-automated-jobs")

    result.setdefault("next_steps", [
        "Use workstream_submit_task to submit a coding task",
        "Use controller_health to check controller status",
    ])
    return result


# Phase configuration parsing, validation, and clearing semantics are in
# phase_config.py — see that module for implementation details and the
# clearing-semantics contract (empty dict vs None return values).
from phase_config import (  # noqa: E402
    VALID_EFFORT_LEVELS,
    _KNOWN_PHASE_WIRE_NAMES,
    _KNOWN_RUNNER_NAMES,
    _parse_default_phase_config_json,
    _parse_phase_configs_json,
    _validate_phase_config_field,
    _REMOVED_CONFIG_PARAM_HINT,
    _reject_removed_config_params,
)


def _parse_required_labels(required_labels: str) -> dict:
    """Parse a labels specification into a labels dict.

    Accepts two input shapes:

    - Comma-separated ``key:value`` pairs (the documented CSV form), e.g.
      ``platform:macos,gpu:true``.
    - A JSON object string, e.g. ``{"platform": "macos", "gpu": "true"}``.

    A leading ``{`` is treated as JSON-object intent: the value is parsed with
    the JSON decoder and never falls through to the CSV splitter. That fallthrough
    is exactly what corrupts ``workstreams.yaml`` — the splitter would break a
    JSON string on its first colon into a mangled single-entry map such as
    ``{'{"platform"': '"macos"}'}``. Malformed JSON (or a non-object) therefore
    yields an empty map rather than a mangled one. Non-string JSON values are
    coerced to strings.

    Only pairs with a non-empty key and non-empty value are included. Pairs
    missing a colon or with an empty key/value are silently ignored.
    """
    stripped = required_labels.strip()
    if stripped.startswith("{"):
        import json as _json
        try:
            parsed = _json.loads(stripped)
        except ValueError:
            return {}
        if not isinstance(parsed, dict):
            return {}
        result = {}
        for key, value in parsed.items():
            key_str = str(key).strip()
            if isinstance(value, bool):
                value_str = "true" if value else "false"
            else:
                value_str = str(value).strip()
            if key_str and value_str:
                result[key_str] = value_str
        return result
    result = {}
    for pair in stripped.split(","):
        parts = pair.strip().split(":", 1)
        if len(parts) == 2 and parts[0].strip() and parts[1].strip():
            result[parts[0].strip()] = parts[1].strip()
    return result


def _parse_dependent_repos(dependent_repos: str) -> list:
    """Parse a comma-separated list of repo URLs into a Python list.

    Also accepts a JSON array string (e.g. '["url1","url2"]').
    Empty entries are dropped. Returns an empty list if the input is empty.
    """
    if not dependent_repos:
        return []
    stripped = dependent_repos.strip()
    if stripped.startswith("["):
        import json as _json
        try:
            parsed = _json.loads(stripped)
            if isinstance(parsed, list):
                return [str(r).strip() for r in parsed if str(r).strip()]
        except ValueError:
            pass
    return [r.strip() for r in stripped.split(",") if r.strip()]


def _parse_completion_listeners(completion_listeners) -> list:
    """Parse the completion_listeners parameter into a list of workstream IDs.

    Accepts the same shapes as dependent_repos: a comma-separated string
    (e.g. ``"ws-orchestrator"``) or a JSON array string
    (e.g. ``'["ws-orchestrator"]'``). Empty entries are dropped so a
    stray ``",  ,"`` does not become a phantom listener. Returns an
    empty list when the input is empty or ``None``; an empty list is
    the inert default and produces no wake-up fan-out.
    """
    if completion_listeners is None:
        return []
    if isinstance(completion_listeners, list):
        return [str(s).strip() for s in completion_listeners if str(s).strip()]
    if not isinstance(completion_listeners, str):
        completion_listeners = str(completion_listeners)
    stripped = completion_listeners.strip()
    if not stripped:
        return []
    if stripped.startswith("["):
        import json as _json
        try:
            parsed = _json.loads(stripped)
            if isinstance(parsed, list):
                return [str(s).strip() for s in parsed if str(s).strip()]
        except ValueError:
            pass
    return [s.strip() for s in stripped.split(",") if s.strip()]


def _parse_activities_param(include_activities) -> str:
    """Normalize include_activities to a comma-separated string.

    Accepts a native Python list, a JSON-array string, or a plain comma-separated
    string.  Returns a normalised comma-separated string (e.g. ``"primary"``).
    """
    if isinstance(include_activities, list):
        joined = ",".join(str(v).strip() for v in include_activities if str(v).strip())
        return joined or "primary"
    if not include_activities:
        return "primary"
    stripped = include_activities.strip()
    if stripped.startswith("["):
        import json as _json
        try:
            parsed = _json.loads(stripped)
            if isinstance(parsed, list):
                joined = ",".join(str(v).strip() for v in parsed if str(v).strip())
                return joined or "primary"
        except ValueError:
            pass
    return stripped or "primary"


# ---------------------------------------------------------------------------
# Commit-language linter for workstream_submit_task
# ---------------------------------------------------------------------------

# Each entry is (compiled_pattern, human_readable_reason).  Patterns are
# checked case-insensitively against each line of the submitted prompt.
# re is already imported at the top of this file.






def _attempt_plan_commit(workstream_id: str, content: str, path: str,
                         commit_message: str) -> dict:
    """Attempt an immediate plan-document commit for a just-registered
    workstream via the existing :func:`project_commit_plan` tool.

    Wraps the call in a try-block so any failure (missing pipeline scope,
    GitHub permission denied, branch protection, network) is reported
    structurally via the ``mode="failed"`` shape. Registration itself
    remains successful in the caller regardless.
    """
    try:
        commit_result = project_commit_plan(
            workstream_id=workstream_id,
            content=content,
            path=path or "",
            branch="",
            commit_message=commit_message or "",
        )
    except PermissionError as e:
        return _plan_failed("insufficient_scope", str(e),
                            "Direct plan commits require the 'pipeline' scope. "
                            "Use workstream_submit_task with a prompt asking the "
                            "agent to write the plan document, or ask the operator "
                            "for a token with pipeline scope.")
    except Exception as e:  # defensive — any unexpected error
        return _plan_failed("internal_error", str(e),
                            "An unexpected error occurred. The workstream is "
                            "registered; retry via project_commit_plan or "
                            "workstream_submit_task.")

    if commit_result.get("ok"):
        return {
            "mode": "committed",
            "path": commit_result.get("path"),
            "branch": commit_result.get("branch"),
            "commit_sha": commit_result.get("commit_sha"),
            "repo": commit_result.get("repo"),
        }

    return _plan_failed(
        "commit_rejected",
        commit_result.get("error", "Unknown commit failure"),
        "The GitHub API rejected the direct commit — most commonly this means "
        "the token does not have 'contents:write' on this repo, the branch is "
        "protected, or the repo_url is misconfigured. The workstream is "
        "registered; call workstream_submit_task with a prompt asking the agent "
        "to write and commit the plan document instead.")


def _attempt_plan_writing_job(workstream_id: str, instructions: str,
                              path: str) -> dict:
    """Attempt to submit a job that writes a plan document based on natural-
    language instructions, for a just-registered workstream.

    The prompt nudges the agent toward committing the plan file at a known
    path so downstream tools (like ``project_read_plan``) can find it
    without additional configuration.
    """
    target_path = path or "docs/plans/<slug>.md (choose an appropriate filename)"
    prompt = (
        "Write a planning document for this workstream at the target path. "
        "Path: " + target_path + "\n\n"
        "The document should describe, in the style of other documents under "
        "docs/plans/, the following intent supplied by the operator:\n\n"
        "--- BEGIN INSTRUCTIONS ---\n"
        + instructions +
        "\n--- END INSTRUCTIONS ---\n\n"
        "Write the file and leave it uncommitted — the harness will commit it "
        "after you finish. Do not run `git commit` yourself, and do not make "
        "any other code changes in this session."
    )
    try:
        # The plan's pull request opens as a draft: it carries only a plan
        # awaiting the owner's approval, which marking it ready for review
        # grants, starting implementation.
        submit_result = workstream_submit_task(
            workstream_id=workstream_id,
            prompt=prompt,
            description="Write planning document",
            auto_create_pr=True,
            create_pr_as_draft=True,
        )
    except PermissionError as e:
        return _plan_failed("insufficient_scope", str(e),
                            "Submitting a plan-writing job requires the 'write' "
                            "scope. Ask the operator for a token with write scope.")
    except Exception as e:  # defensive
        return _plan_failed("internal_error", str(e),
                            "An unexpected error occurred while submitting the "
                            "plan-writing job. The workstream is registered; "
                            "retry via workstream_submit_task.")

    if submit_result.get("ok"):
        return {
            "mode": "submitted",
            "job_id": submit_result.get("jobId"),
            "path_hint": path or None,
        }

    return _plan_failed(
        "submit_rejected",
        submit_result.get("error", "Unknown submit failure"),
        "The controller rejected the task submission — usually because no "
        "agents are connected. The workstream is registered; retry "
        "workstream_submit_task once an agent is available.")


def _plan_failed(reason: str, error: str, fallback_instructions: str) -> dict:
    """Build the structured failure payload attached to
    :func:`workstream_register`'s ``plan`` field. Kept as a helper so the
    two follow-up paths return the same shape."""
    return {
        "mode": "failed",
        "reason": reason,
        "error": error,
        "fallback_instructions": fallback_instructions,
    }




# Sentinel for "argument not supplied" on workspace_update_config
# parameters whose empty-string value carries meaning distinct from
# absence (e.g. ``slack_team_id=""`` explicitly clears the Slack
# connection, while omitting ``slack_team_id`` leaves it unchanged).
_WORKSPACE_UNSET = "\0__workspace_unset__\0"








def _archive_many(workstream_ids, archive_slack_channel: bool,
                  archive: bool) -> dict:
    """Apply archive or unarchive to each id, reporting per-id outcomes.

    Sequential and independent: one workstream that refuses to archive — the
    usual cause being a job still running on it — must not decide the fate of
    the others in the batch. The caller wants to know which moved and which
    did not, which is why a partial failure is still a successful call.

    Args:
        workstream_ids: Ids in any shape :func:`_parse_completion_listeners`
            accepts — a list, a comma-separated string, or a JSON array.
        archive_slack_channel: Passed through to the archive path; ignored
            when unarchiving.
        archive: True to archive, False to unarchive.

    Returns:
        Dictionary with ``results`` (one entry per id, in the order given),
        ``succeeded`` and ``failed`` counts.
    """
    ids = _parse_completion_listeners(workstream_ids)
    if not ids:
        return {
            "ok": False,
            "error": "No workstream ids supplied.",
            "next_steps": ["Pass a list, a comma-separated string, or a JSON array"],
        }

    seen = set()
    results = []
    for workstream_id in ids:
        if workstream_id in seen:
            # A repeated id would otherwise archive once and then report a
            # confusing second outcome for the same workstream.
            continue
        seen.add(workstream_id)

        if archive:
            outcome = workstream_archive(
                workstream_id=workstream_id,
                archive_slack_channel=archive_slack_channel,
            )
        else:
            outcome = workstream_unarchive(workstream_id=workstream_id)

        entry = {"workstream_id": workstream_id,
                 "ok": bool(outcome.get("ok", True))}
        for field in ("error", "archivedAt", "activeJobIds",
                      "slackChannelArchived", "slackChannelArchiveError"):
            if isinstance(outcome, dict) and field in outcome:
                entry[field] = outcome[field]
        results.append(entry)

    succeeded = sum(1 for r in results if r["ok"])
    return {
        "ok": True,
        "results": results,
        "succeeded": succeeded,
        "failed": len(results) - succeeded,
    }








# -- Tier 2: Pipeline-capable workstreams only ------------------------------









# -- Tier 3: Memory tools ---------------------------------------------------


def _resolve_scope_context(
    scope: str = "repo",
    repo_url: str = "",
    branch: str = "",
    workstream_id: str = "",
) -> tuple[str, str, Optional[dict]]:
    """Turn a ``scope`` selector into the repo/branch filters it implies.

    The three scopes differ in how much they narrow, not in where the values
    come from — that stays :func:`_resolve_branch_context`. Shared by every
    memory tool that exposes ``scope`` so the selector cannot come to mean
    different things in different tools.

    Args:
        scope: ``repo`` (current repository, every branch), ``branch``
            (one branch of it), or ``all`` (no filtering).
        repo_url: Explicit repository URL.
        branch: Explicit branch name.
        workstream_id: Workstream to resolve repo/branch from.

    Returns:
        ``(repo_url, branch, error_dict_or_None)``. Either filter may be
        empty, which means "do not narrow on this".
    """
    if scope not in ("repo", "branch", "all"):
        return ("", "", {
            "ok": False,
            "error": f"Invalid scope '{scope}'. Must be 'repo', 'branch', or 'all'.",
        })

    err = _repo_scope_error(repo_url, branch)
    if err:
        return ("", "", err)

    if scope == "all" and not repo_url and not workstream_id:
        if _get_workspace_scopes():
            # A scoped token (a job token) must not read across workspaces;
            # an unfiltered scope='all' would do exactly that. Memory entries
            # carry no workspace, so there is nothing to filter on — refuse.
            return ("", "", {
                "ok": False,
                "error": "A workspace-scoped token cannot search every repository "
                         "(scope='all' with no repository or workstream). Name a "
                         "repository or workstream in your own workspace, or use "
                         "scope='repo'.",
                "next_steps": [
                    "Set scope to 'repo', or name a workstream in your own workspace",
                ],
            })
        # Unscoped caller explicitly requested everything: no filtering.
        return ("", "", None)

    if scope == "branch":
        # Need both repo and branch — use the strict resolver.
        if workstream_id or not (repo_url and branch):
            return _resolve_branch_context(
                workstream_id=workstream_id, repo_url=repo_url, branch=branch,
                require_branch=True,
            )
        return (repo_url, branch, None)

    # scope == "repo" (or "all" with an explicit repo/workstream) — need at
    # least repo_url, and do not narrow to a branch unless one was given.
    effective_repo, effective_branch = repo_url, branch
    if workstream_id or not repo_url:
        effective_repo, effective_branch, err = _resolve_branch_context(
            workstream_id=workstream_id, repo_url=repo_url, branch=branch,
            require_branch=False,
        )
        if err:
            return ("", "", err)
    if scope == "repo" and not branch:
        effective_branch = ""
    return (effective_repo, effective_branch, None)


def _repo_scope_error(repo_url: str, branch: str) -> Optional[dict]:
    """Return the refusal for a directly named repository outside the
    caller's workspace scope, or ``None`` when it is in scope (or unscoped).

    Args:
        repo_url: The repository the caller named; empty passes.
        branch: The branch the caller named, or empty for the whole repository.

    Returns:
        An ``ok=False`` error dict, or ``None``.
    """
    try:
        _require_repo_in_scope(repo_url, branch)
    except PermissionError as e:
        return {
            "ok": False,
            "error": str(e),
            "next_steps": ["Address a workstream or repository in your own workspace"],
        }
    return None


def _resolve_branch_context(
    workstream_id: str = "",
    repo_url: str = "",
    branch: str = "",
    require_branch: bool = True,
) -> tuple[str, str, Optional[dict]]:
    """Resolve repo_url and branch from workstream_id if needed.

    When neither ``workstream_id`` nor ``repo_url`` is supplied, falls back
    to the workstream identified by the in-flight request's HMAC temp token
    (see :func:`_get_token_workstream_id`). This lets job-scoped callers
    (Claude Code / opencode agents) invoke branch-aware tools like
    :func:`memory_store` with only the content payload — the workstream the
    job is bound to is inferred from the bearer.

    Args:
        workstream_id: Workstream to look up repo/branch from.
        repo_url: Explicit repository URL.
        branch: Explicit branch name.
        require_branch: If False, only repo_url is required (branch may
            be empty).  Defaults to True for backward compatibility.

    The *effective* repository and branch — after a ``workstream_id`` or the
    token context has filled them, and with an explicit branch override kept —
    must belong to the caller's workspace scope (:func:`_require_repo_in_scope`);
    otherwise the error explains the refusal. Authorizing the resolved values
    rather than the raw arguments is what closes the override path, where a
    scoped caller supplies its own ``workstream_id`` and an explicit branch on a
    shared repository that belongs to another workspace, with no ``repo_url`` for
    an up-front check to see. Unscoped callers are not restricted.

    Returns:
        (repo_url, branch, error_dict_or_None)
    """
    if repo_url and (branch or not require_branch):
        err = _repo_scope_error(repo_url, branch)
        if err:
            return ("", "", err)
        return (repo_url, branch, None)

    if workstream_id:
        ws = _find_workstream(workstream_id)
        if ws is None:
            return ("", "", {
                "ok": False,
                "error": f"Workstream '{workstream_id}' not found",
                "next_steps": ["Use workstream_list to find valid workstream IDs"],
            })
        repo_url = repo_url or ws.get("repoUrl", "")
        branch = branch or ws.get("defaultBranch", "")

    # Token-context fallback: when neither the workstream_id arg nor an
    # explicit repo_url was provided, try the workstream bound to the
    # in-flight request's HMAC temp token. This used to fire only for
    # ``require_branch=False`` callers; extending it to the strict
    # ``require_branch=True`` path means job-scoped tools like
    # :func:`memory_store` can be called with just the content payload —
    # the workstream the job runs on supplies the repo/branch automatically
    # via the temp token's payload. Explicit ``workstream_id`` /
    # ``repo_url`` arguments still win when provided (override path).
    if not repo_url and not workstream_id:
        token_ws_id = _get_token_workstream_id()
        if token_ws_id:
            ws = _find_workstream(token_ws_id)
            if ws:
                repo_url = repo_url or ws.get("repoUrl", "")
                branch = branch or ws.get("defaultBranch", "")

    missing = []
    if not repo_url:
        missing.append("repo_url")
    if require_branch and not branch:
        missing.append("branch")
    if missing:
        if require_branch:
            next_steps = [
                "Provide repo_url and branch directly, or",
                "Provide workstream_id to resolve them from the workstream config, or",
                "Call from a job session whose HMAC token resolves to a"
                " registered workstream",
            ]
        else:
            next_steps = [
                "Provide repo_url directly, or",
                "Provide workstream_id to resolve the repo URL from the"
                " workstream config, or",
                "Call from a job session whose HMAC token resolves to a"
                " registered workstream",
            ]
        return ("", "", {
            "ok": False,
            "error": f"Either ({' + '.join(missing)}) or workstream_id is required",
            "next_steps": next_steps,
        })

    err = _repo_scope_error(repo_url, branch)
    if err:
        return ("", "", err)
    return (repo_url, branch, None)












# ---------------------------------------------------------------------------
# Messaging tools
# ---------------------------------------------------------------------------




# ---------------------------------------------------------------------------
# GitHub PR tools
# ---------------------------------------------------------------------------


# Pull-request-by-branch lookup lives in pr_lookup for length; re-exported here
# so the GitHub tools and the test suite keep reaching it through ``server``.
from pr_lookup import (  # noqa: E402
    PR_STATES,
    _PR_STATE_QUERIES,
    _find_pr_by_branch,
    _find_open_pr_by_branch,
    _find_recent_pr_by_branch,
    _resolve_effective_pr,
)















def _dismiss_copilot_review(owner: str, repo: str, pr_number: int) -> dict:
    """Dismiss the most recent dismissible Copilot review on a pull request.

    Looks for reviews from the copilot bot (login contains 'copilot') and
    dismisses the most recent one that is in APPROVED or CHANGES_REQUESTED
    state, which allows a fresh review to be requested.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: Pull request number.

    Returns:
        dict with ok=True if a review was dismissed, ok=False otherwise.
    """
    reviews = _github_request("GET", f"/repos/{owner}/{repo}/pulls/{pr_number}/reviews")
    if not isinstance(reviews, list):
        if isinstance(reviews, dict):
            return reviews
        return {"ok": False, "error": "Failed to list reviews"}

    dismissible = [
        r for r in reviews
        if isinstance(r.get("user"), dict)
        and _is_copilot_login(r.get("user", {}).get("login", ""))
        and r.get("state") in ("APPROVED", "CHANGES_REQUESTED")
    ]

    if not dismissible:
        return {"ok": False, "error": "No dismissible Copilot reviews found"}

    most_recent = max(dismissible, key=lambda r: r.get("submitted_at", ""))
    review_id = most_recent["id"]
    result = _github_request(
        "PUT",
        f"/repos/{owner}/{repo}/pulls/{pr_number}/reviews/{review_id}/dismissals",
        {"message": "Dismissing prior Copilot review to allow re-review"},
    )
    if isinstance(result, dict) and result.get("id"):
        return {"ok": True}
    if isinstance(result, dict) and "ok" in result:
        return result
    return {"ok": False, "error": str(result)}


COPILOT_REVIEWER_LOGIN = "copilot"


def _is_copilot_login(login: str) -> bool:
    """Returns True if ``login`` identifies a GitHub Copilot account.

    GitHub exposes Copilot under multiple login strings depending on the
    endpoint, empirically observed on this repo:

    - ``"copilot-pull-request-reviewer"`` — the bot login returned by the
      GraphQL ``suggestedActors`` query and used by the
      ``requestReviews`` mutation.
    - ``"copilot-pull-request-reviewer[bot]"`` — the ``user.login`` on
      review objects returned by ``GET /pulls/N/reviews``.
    - ``"Copilot"`` — the ``user.login`` on review-comment objects
      returned by ``GET /pulls/N/comments``.

    Matching all forms with a case-insensitive substring check on
    ``"copilot"`` is safe because it does not collide with any real user
    or team slug that could legitimately request a review (GitHub reserves
    the ``copilot`` name).
    """
    if not isinstance(login, str):
        return False
    return COPILOT_REVIEWER_LOGIN in login.lower()


# GraphQL query used to discover the PR node ID and the Copilot bot's ID
# in a single round-trip. ``suggestedActors`` with ``CAN_BE_ASSIGNED``
# returns Copilot when the repository has Copilot code review enabled.
_COPILOT_LOOKUP_QUERY = """
query CopilotLookup($owner: String!, $name: String!, $number: Int!) {
  repository(owner: $owner, name: $name) {
    pullRequest(number: $number) { id }
    suggestedActors(first: 100, capabilities: [CAN_BE_ASSIGNED]) {
      nodes {
        __typename
        login
        ... on Bot { id }
        ... on User { id }
      }
    }
  }
}
"""


# NOTE: The GraphQL requestReviews mutation with userIds was the prior approach,
# but it fails for Bot node IDs because userIds only accepts User-type nodes.
# Passing a Bot node ID (e.g. BOT_kgDOC9w8XQ) raises:
#   "Could not resolve to User node with the global id of 'BOT_...'."
# The REST endpoint uses string logins instead, which works for Bot accounts.
# The constant below is preserved as documentation of the failure mode.
_REQUEST_REVIEWS_MUTATION = """
mutation RequestCopilotReview($pullRequestId: ID!, $userIds: [ID!]!) {
  requestReviews(input: {pullRequestId: $pullRequestId, userIds: $userIds, union: true}) {
    pullRequest {
      reviewRequests(first: 100) {
        nodes {
          requestedReviewer {
            __typename
            ... on Bot { login }
            ... on User { login }
          }
        }
      }
    }
  }
}
"""


def _graphql_error_message(result: dict) -> str:
    """Return the first GraphQL error message from a response, or ''."""
    errors = result.get("errors") if isinstance(result, dict) else None
    if isinstance(errors, list) and errors:
        first = errors[0] or {}
        if isinstance(first, dict):
            return first.get("message", "") or ""
    return ""


def _is_already_reviewed_error(message: str) -> bool:
    """Detect the GraphQL error GitHub returns when Copilot has already
    reviewed the PR and a fresh review must be requested by dismissing
    the prior one first.
    """
    if not isinstance(message, str) or not message:
        return False
    lowered = message.lower()
    return (
        "already" in lowered
        or "cannot be requested" in lowered
        or "duplicate" in lowered
    )


def _lookup_copilot_review_targets(owner: str, repo: str,
                                   pr_number: int) -> dict:
    """Discover the PR's GraphQL node ID and Copilot's bot ID.

    Returns a dict with ``ok=True`` and ``pr_id``/``bot_id`` keys on
    success. Returns an ``ok=False`` dict on transport errors, on a
    missing PR, or when Copilot is not in the suggested-actors list
    (which means Copilot code review is not enabled for the repo).
    """
    variables = {"owner": owner, "name": repo, "number": pr_number}
    result = _github_graphql_request(_COPILOT_LOOKUP_QUERY, variables)

    if isinstance(result, dict) and result.get("ok") is False:
        return result
    if not isinstance(result, dict) or "data" not in result:
        message = _graphql_error_message(result) if isinstance(result, dict) else ""
        return {"ok": False,
                "error": message or "Unexpected response from GitHub GraphQL"}
    if "errors" in result:
        return {"ok": False,
                "error": f"GraphQL error: {_graphql_error_message(result)}"}

    repo_data = (result.get("data") or {}).get("repository") or {}
    pr = repo_data.get("pullRequest") or {}
    pr_id = pr.get("id")
    if not pr_id:
        return {"ok": False, "error": f"PR #{pr_number} not found"}

    actors = ((repo_data.get("suggestedActors") or {}).get("nodes") or [])
    bot_id = None
    bot_login = None
    for actor in actors:
        if not isinstance(actor, dict):
            continue
        if actor.get("__typename") != "Bot":
            continue
        if _is_copilot_login(actor.get("login", "")):
            bot_id = actor.get("id")
            bot_login = actor.get("login")
            break

    if not bot_id:
        return {"ok": False, "error": (
            "Copilot is not available as a reviewer for this repository. "
            "Enable Copilot code review in the repository settings.")}

    return {"ok": True, "pr_id": pr_id, "bot_id": bot_id, "bot_login": bot_login}


def _request_reviews_via_rest(owner: str, repo: str, pr_number: int,
                              bot_login: str) -> dict:
    """Request a review via the REST endpoint using the bot's login string.

    The GraphQL ``requestReviews`` mutation's ``userIds`` field only accepts
    User-type node IDs.  Passing a Bot node ID (e.g. ``BOT_kgDOC9w8XQ``)
    raises "Could not resolve to User node with the global id of 'BOT_...'".
    The REST endpoint uses string logins instead of typed GraphQL node IDs
    and correctly handles Bot accounts such as
    ``"copilot-pull-request-reviewer"``.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: Pull request number.
        bot_login: The bot's GitHub login string (e.g.
            ``"copilot-pull-request-reviewer"``), obtained from the
            CopilotLookup query's ``suggestedActors`` connection.

    Returns:
        The PR object dict (includes ``requested_reviewers``) on success,
        or an ``ok=False`` error dict on failure.
    """
    return _github_request(
        "POST",
        f"/repos/{owner}/{repo}/pulls/{pr_number}/requested_reviewers",
        {"reviewers": [bot_login]},
    )


def _copilot_in_rest_response(rest_response: dict) -> bool:
    """True when a REST requested_reviewers response includes the Copilot bot.

    Checks the ``requested_reviewers`` array in the PR object returned by
    ``POST /repos/{owner}/{repo}/pulls/{n}/requested_reviewers``.  Each
    entry has a ``login`` field; this helper accepts all login forms that
    ``_is_copilot_login`` recognises (e.g.
    ``"copilot-pull-request-reviewer"``, ``"Copilot"``,
    ``"copilot-pull-request-reviewer[bot]"``).

    Never trusts a 2xx status alone — always checks the reviewer list so
    silent no-ops are detected.
    """
    if not isinstance(rest_response, dict):
        return False
    for reviewer in (rest_response.get("requested_reviewers") or []):
        if isinstance(reviewer, dict) and _is_copilot_login(reviewer.get("login", "")):
            return True
    return False


def _list_pr_reviews(owner: str, repo: str, pr_number: int):
    """List every review on a pull request, following pagination.

    The reviews endpoint returns at most 100 reviews per page, so a long-lived
    PR's newest reviews can sit beyond the first page; reading every page is
    what lets a caller reason about the latest review.

    Args:
        owner: The repository owner.
        repo: The repository name.
        pr_number: The pull request number.

    Returns:
        The list of raw review objects from every page, or the error dict from
        the first request that failed or returned something other than a list.
    """
    all_reviews = []
    page = 1
    while True:
        result = _github_request(
            "GET",
            f"/repos/{owner}/{repo}/pulls/{pr_number}/reviews?per_page=100&page={page}",
        )
        if isinstance(result, dict) and result.get("ok") is False:
            return result
        if not isinstance(result, list):
            return {"ok": False, "error": "Unexpected response listing PR reviews"}
        all_reviews.extend(result)
        if len(result) < 100:
            return all_reviews
        page += 1


def _copilot_quota_block(owner: str, repo: str, pr_number: int,
                         prior_reviews) -> Optional[dict]:
    """Return a quota-refusal dict when Copilot refused the new review request.

    Copilot posts an out-of-quota refusal as a review body rather than failing
    the review request, so a request GitHub accepted can still mean no review
    will run. This reads the PR's reviews and, when the most recent Copilot
    review posted since ``prior_reviews`` (the listing taken before the
    request) is that refusal, returns a refusal dict so the caller reports the
    gap instead of claiming success. A notice from an earlier attempt is not a
    refusal of this one. Returns ``None`` when there is no such notice, or when
    either listing failed and old and new reviews cannot be told apart.
    """
    # TODO(review): a refusal posted asynchronously after this immediate listing is missed; confirm the notice is synchronous.
    reviews = _list_pr_reviews(owner, repo, pr_number)
    if not isinstance(reviews, list) or not isinstance(prior_reviews, list):
        return None
    notice = github_api.latest_copilot_quota_notice(
        reviews, _is_copilot_login,
        exclude_ids={r.get("id") for r in prior_reviews if isinstance(r, dict)})
    if notice is None:
        return None
    return {
        "ok": False,
        "quota_exceeded": True,
        "error": (
            "Copilot declined the review: the account that requested it has "
            "insufficient remaining quota. No Copilot review will run until "
            "the quota is restored."),
    }


def _request_copilot_review(owner: str, repo: str, pr_number: int) -> dict:
    """Request a GitHub Copilot review on a pull request.

    Uses the REST ``POST /repos/{owner}/{repo}/pulls/{n}/requested_reviewers``
    endpoint with the bot's login string obtained from the GraphQL
    ``suggestedActors`` query.

    The GraphQL ``requestReviews`` mutation was the prior approach, but it
    fails for Bot accounts: ``userIds`` only accepts User-type node IDs.
    Passing a Bot node ID (``BOT_kgDOC9w8XQ``) raises "Could not resolve
    to User node with the global id of 'BOT_...'".  The REST endpoint uses
    string logins and handles Bot accounts correctly.

    If Copilot has already reviewed the PR, the prior review is dismissed
    and the request is retried, making this call idempotent.

    Verifies success by checking that the bot appears in the post-request
    ``requested_reviewers`` list — never trusts a 2xx status alone.

    NOTE: These tests use mocks; the only end-to-end verification is to
    manually call the tool against a real PR and confirm Copilot appears
    in the requested_reviewers list.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: Pull request number.

    Returns:
        dict with ok=True on success or ok=False with error details.
    """
    lookup = _lookup_copilot_review_targets(owner, repo, pr_number)
    if not lookup.get("ok"):
        return lookup

    bot_login = lookup["bot_login"]
    prior_reviews = _list_pr_reviews(owner, repo, pr_number)

    result = _request_reviews_via_rest(owner, repo, pr_number, bot_login)

    if _copilot_in_rest_response(result):
        quota = _copilot_quota_block(owner, repo, pr_number, prior_reviews)
        if quota is not None:
            return quota
        return {"ok": True}

    error_message = result.get("error", "") if isinstance(result, dict) else ""

    # If the REST API reported "already reviewed" (or "cannot be requested"),
    # dismiss the prior Copilot review and retry once.
    if _is_already_reviewed_error(error_message):
        dismiss = _dismiss_copilot_review(owner, repo, pr_number)
        if not dismiss.get("ok"):
            return {"ok": False,
                    "error": f"Review request failed: {error_message}"}
        retry = _request_reviews_via_rest(owner, repo, pr_number, bot_login)
        if _copilot_in_rest_response(retry):
            quota = _copilot_quota_block(owner, repo, pr_number, prior_reviews)
            if quota is not None:
                return quota
            return {"ok": True}
        retry_error = retry.get("error", "") if isinstance(retry, dict) else ""
        if retry_error:
            return {"ok": False,
                    "error": f"Retry did not add Copilot: {retry_error}"}
        return {"ok": False,
                "error": f"Retry did not add Copilot as a reviewer. Response: {retry}"}

    if error_message:
        return {"ok": False, "error": f"Review request failed: {error_message}"}

    if isinstance(result, dict) and result.get("ok") is False:
        return result

    # Request returned a 2xx-like shape but the bot is not present in
    # requested_reviewers — the request silently no-op'd.
    return {
        "ok": False,
        "error": (
            "Copilot was not added as a reviewer. The REST API call "
            "returned no errors but the post-request requested_reviewers "
            "does not include the Copilot bot. Check that Copilot code "
            "review is enabled for this repository."),
    }




# ---------------------------------------------------------------------------
# GitHub file and pipeline tools
# ---------------------------------------------------------------------------

# Size limit for github_read_file — reject files over this threshold.
_GITHUB_READ_FILE_SIZE_LIMIT = 1_048_576  # 1 MB










# Tracker HTTP helpers are in tracker_client.py (imported above).

# -- Tracker tools -----------------------------------------------------------



# ---------------------------------------------------------------------------
# Workspace secrets tools
# ---------------------------------------------------------------------------







# ---------------------------------------------------------------------------
# Tool modules
#
# Imported last, after `mcp` and every helper above exist, because the modules
# decorate at import time and call back into this one. The names are re-exported
# so that `server.<tool>` keeps resolving for the test suite.
#
# Every tool but the three above is registered here, so nothing may serve
# before these have run — hence `main` being invoked below rather than where
# it is defined.
# ---------------------------------------------------------------------------

from project_tools import (  # noqa: E402
    project_create_branch,
    project_verify_branch,
    project_commit_plan,
    project_read_plan,
)
from memory_tools import (  # noqa: E402
    memory_recall,
    memory_store,
    memory_namespaces,
    inference_health,
    consult,
)
from workspace_tools import (  # noqa: E402
    workspace_update_config,
    workspace_get_config,
    workspace_secret_list_names,
    workspace_secret_render_file,
    workstream_introspect,
)
from messaging_tools import (  # noqa: E402
    send_message,
    await_message,
    mailbox_peek,
    job_report_blocked,
    send_alert,
)
from workstream_config_tools import (  # noqa: E402
    workstream_register,
    workstream_update_config,
    phase_config_explain,
)
from workstream_submit_tools import (  # noqa: E402
    workstream_submit_task,
)
from workstream_tools import (  # noqa: E402
    workstream_list,
    workstream_get_status,
    workstream_get_job,
    workstream_archive,
    workstream_unarchive,
    workstream_archive_many,
    workstream_unarchive_many,
    workstream_delete,
    workstream_context,
)
from throughput_tools import throughput_window  # noqa: F401,E402
from github_tools import (  # noqa: E402
    github_pr_find,
    github_pr_review_comments,
    github_pr_reviews,
    github_pr_conversation,
    github_pr_reply,
    github_list_open_prs,
    github_create_pr,
    github_update_pr,
    github_request_copilot_review,
    github_read_file,
    github_pr_check_status,
    github_pr_labels,
)
from github_actions_tools import (  # noqa: E402
    github_list_workflow_runs,
    github_workflow_run_status,
    github_job_logs,
    github_run_artifacts,
    github_list_runners,
)
from github_lifecycle_tools import (  # noqa: E402
    github_set_pr_state,
    github_start_test_run,
    github_rerun_failed_jobs,
)
from tracker_tools import (  # noqa: E402
    tracker_list_projects,
    tracker_create_project,
    tracker_update_project,
    tracker_delete_project,
    tracker_list_releases,
    tracker_create_release,
    tracker_update_release,
    tracker_delete_release,
    tracker_create_task,
    tracker_get_task,
    tracker_list_tasks,
    tracker_update_task,
    tracker_delete_task,
    tracker_search_tasks,
    tracker_project_summary,
    tracker_add_artifact,
    tracker_list_artifacts,
    tracker_delete_artifact,
)
from incident_tools import incident_report, incident_list, incident_summary  # noqa: F401,E402


# Startup lives in its own module and is imported here, last of all, so that
# `main` cannot be reached until every tool above has registered.
from startup import main  # noqa: E402

if __name__ == "__main__":
    main()
