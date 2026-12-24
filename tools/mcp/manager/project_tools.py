"""
Project and planning-document tools for the AR Manager MCP server.

Split out of ``server.py`` for length. The tools are unchanged; only their
address is. See ``tracker_tools`` for the conventions this module follows —
the ``_tools`` suffix that makes it visible to tool discovery, and reaching
anything defined in ``server`` through the module rather than by import, so
the suite's patches still apply. Helpers and constants stay in ``server.py``.
"""

import base64
import re
from urllib.parse import quote

import github_api
import plan_front_matter
import server
import workstream_config_tools
from server import mcp


@mcp.tool()
def project_create_branch(
    workstream_id: str = "",
    repo_url: str = "",
    plan_title: str = "",
    plan_content: str = "",
    justification: str = "",
    confirmation_token: str = "",
    checked_workstreams: str = "",
) -> dict:
    """Create a planning branch and dispatch the project-manager agent job.

    The workflow this dispatches registers a workstream, so the call passes the
    controller's registration gate first, exactly as ``workstream_register``
    does and with the same arguments: the justification is recorded and
    announced to the owner, the workspace cap and the duplicate-work refusal
    apply, and the first call is refused with a ``confirmationToken`` that a
    second call must return together with ``checked_workstreams``. The gate
    judges the branch ``project/plan-<slugified plan_title>``; the workflow
    adds a timestamp to it. Nothing is dispatched until the gate clears it.

    This registers a new workstream, so the same rule applies as to
    ``workstream_register``: a workstream is a collection of work that fits
    together and lives for many days while a project completes — not a commit,
    and not a PR per change. Use this to start a genuinely new project. Do not
    use it for a one-off — a single-sentence or single-file change, a doc tweak,
    or to record owner decisions about work that already has a workstream; owner
    input on active work is a task on that work's existing workstream, not a
    reason to create a new branch and workstream.

    This triggers the project-manager job of the "Master Agent Dispatch"
    GitHub Actions workflow, which will:
    1. Create a timestamped branch (e.g., project/plan-20260301-143022-title)
    2. Optionally commit a plan document
    3. Register a new workstream for the branch
    4. Submit a planning agent to refine the plan

    The branch name is determined by the workflow (based on the current
    date and plan title), so it cannot be returned immediately. Use
    workstream_list after the workflow completes to see the new workstream.

    The repository is resolved in priority order:
    1. If ``repo_url`` is provided, use it directly.
    2. If ``workstream_id`` is provided, resolve from the workstream config.
    3. If neither is provided, default to ``almostrealism/common`` on master.

    Args:
        workstream_id: Optional source workstream (from workstream_list).
        repo_url: Optional repository URL (HTTPS or SSH). Overrides workstream.
        plan_title: Short title for the plan branch. Slugified into the
            branch name; the timestamp is kept so two runs of the same
            title on one day do not collide.
        plan_content: Optional markdown content for the initial plan
            document. When given, it is committed to the branch as
            ``docs/plans/PLAN-<date>-<slug>.md`` before the agent starts,
            and the agent refines that document rather than surveying the
            project for a task of its own.
        justification: Why this is a new body of work with no home among the
            existing workstreams; see ``workstream_register``. Recorded
            permanently and shown to the owner.
        confirmation_token: The token from the first call's refusal; see
            ``workstream_register``.
        checked_workstreams: The statement of the workstreams checked; see
            ``workstream_register``.

    Returns:
        Dictionary confirming the workflow was dispatched.
    """
    server._require_scope("pipeline")
    err = server._check_short_strings(
        workstream_id=workstream_id, repo_url=repo_url, plan_title=plan_title,
    )
    if err:
        return err
    if plan_content:
        err = server._check_length(plan_content, "plan_content", server.MAX_CONTENT_LEN)
        if err:
            return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("project_create_branch", workstream_id=workstream_id,
           repo_url=repo_url, plan_title=plan_title)

    # Resolve repository URL and base branch. The base is left empty here and
    # resolved from GitHub below once owner/repo are known, so a repository
    # whose default branch is not "master" branches from the right place.
    effective_repo = None
    effective_base = ""

    if repo_url:
        effective_repo = repo_url
    elif workstream_id:
        ws = server._find_workstream(workstream_id)
        if ws is None:
            return {
                "ok": False,
                "error": f"Workstream '{workstream_id}' not found",
                "next_steps": ["Use workstream_list to find valid workstream IDs"],
            }
        server._set_github_org(ws)
        effective_repo = ws.get("repoUrl")
        effective_base = ws.get("baseBranch", "")

    if not effective_repo:
        effective_repo = "https://github.com/almostrealism/common"

    owner_repo = server._extract_owner_repo(effective_repo)
    if not owner_repo:
        return {
            "ok": False,
            "error": f"Cannot parse owner/repo from: {effective_repo}",
            "next_steps": ["Provide a valid repo_url (HTTPS or SSH format)"],
        }

    owner, repo = owner_repo
    if not effective_base:
        effective_base = github_api.default_branch(owner, repo)

    # The gate refuses, records and announces before anything is dispatched.
    gate_body = {"defaultBranch": _planned_branch(plan_title), "baseBranch": effective_base,
                 "repoUrl": effective_repo, "dispatchOnly": True}
    gate_body.update(workstream_config_tools.registration_gate_fields(
        justification, confirmation_token, checked_workstreams))
    gate = server._controller_post("/api/workstreams", gate_body)
    if not gate.get("ok") or not gate.get("cleared"):
        if gate.get("refusal"):
            return workstream_config_tools.explain_gate_refusal(gate)
        gate["ok"] = False
        gate.setdefault("error", "The registration gate did not clear this dispatch.")
        return gate

    inputs = {"agent": "project-manager"}
    if plan_title:
        inputs["plan_title"] = plan_title
    if plan_content:
        inputs["plan_content"] = plan_content

    # The planning job lives alongside the other merge-triggered agent jobs in
    # master-agent-dispatch.yaml; `agent` selects it so a dispatch does not also
    # run the documentation review and the defect hunt.
    result = server._github_request(
        "POST",
        f"/repos/{owner}/{repo}/actions/workflows/master-agent-dispatch.yaml/dispatches",
        {"ref": effective_base, "inputs": inputs},
    )

    if result.get("ok") or result.get("status") == 204:
        return {
            "ok": True,
            "triggered": True,
            "repo": f"{owner}/{repo}",
            "next_steps": [
                "The workflow will create a new branch and register a workstream",
                "Wait 1-2 minutes, then call workstream_list to find the new workstream",
                "The workflow creates a branch named like 'project/plan-YYYYMMDD-HHMMSS-title'",
            ],
        }

    result.setdefault("next_steps", [
        "Check that the master-agent-dispatch.yaml workflow exists in the repository",
        "Verify the GitHub token has 'actions:write' permission",
    ])
    return result

def _planned_branch(plan_title: str) -> str:
    """Return the branch name the registration gate judges a planning branch
    by: ``project/plan-`` and the slugified title, without the timestamp the
    workflow adds, so the first and second call of the gate agree on it."""
    slug = re.sub(r"[^a-z0-9]+", "-", (plan_title or "").lower()).strip("-")
    return "project/plan-" + (slug or "untitled")


@mcp.tool()
def project_verify_branch(
    workstream_id: str,
    branch: str = "",
    plan_file: str = "",
) -> dict:
    """Dispatch the verify-completion workflow to validate branch work.

    This triggers a GitHub Actions workflow that checks whether the work
    on a branch meets the criteria defined in the planning document.

    Verification is always against the planning *document* — never against
    the workstream's stored ``planInstructions`` (a record of original
    intent, not a specification; see ``workstream_register``). The
    document is what an operator or agent can revise as work legitimately
    proceeds, so it is what the agent is instructed to check the branch
    against.

    Args:
        workstream_id: Workstream to verify (from workstream_list).
        branch: Branch to verify (default: workstream's defaultBranch).
        plan_file: Path to plan file for verification criteria. Defaults
            to the workstream's configured ``planningDocument`` when
            omitted.

    Returns:
        Dictionary confirming the workflow was dispatched.
    """
    server._require_scope("pipeline")
    err = server._check_short_strings(
        workstream_id=workstream_id, branch=branch, plan_file=plan_file,
    )
    if err:
        return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("project_verify_branch", workstream_id=workstream_id, branch=branch)

    ws = server._find_workstream(workstream_id)
    if ws is None:
        return {
            "ok": False,
            "error": f"Workstream '{workstream_id}' not found",
            "next_steps": ["Use workstream_list to find valid workstream IDs"],
        }

    # Archived workstreams are read-only. Dispatching the verify-completion
    # workflow runs an agent on the archived round's branch, which is new work
    # on it, so it is refused for the same reason a submit is. History and
    # context stay readable; unarchive the workstream first to verify it.
    if ws.get("archived"):
        # Pass the already-resolved ``ws`` so the guard reads its archived flag
        # directly rather than re-fetching through _find_workstream, whose
        # second lookup could fail transiently and return None — read as "not
        # archived", dispatching the workflow onto the frozen round.
        return server._archived_workstream_error(
            "verify the branch", workstream_id, ws=ws)
    # An explicit branch override is the branch the workflow runs on, so a
    # live workstream_id must not carry a dispatch onto another round's
    # archived branch in the same repository.
    if branch and branch != ws.get("defaultBranch"):
        archived_err = server._archived_branch_error(
            "verify the branch", ws.get("repoUrl", ""), branch)
        if archived_err:
            return archived_err

    server._set_github_org(ws)

    repo_url = ws.get("repoUrl")
    if not repo_url:
        return server._pipeline_error(workstream_id, "repo_url is not configured")

    owner_repo = server._extract_owner_repo(repo_url)
    if not owner_repo:
        return {
            "ok": False,
            "error": f"Cannot parse owner/repo from: {repo_url}",
            "next_steps": ["Use workstream_update_config to fix repo_url"],
        }

    owner, repo = owner_repo
    effective_branch = branch or ws.get("defaultBranch", "")
    if not effective_branch:
        return {
            "ok": False,
            "error": "No branch specified and workstream has no defaultBranch",
            "next_steps": ["Provide the branch parameter explicitly"],
        }

    effective_plan_file = plan_file or ws.get("planningDocument", "")

    inputs = {}
    if effective_plan_file:
        inputs["plan_file"] = effective_plan_file

    # The workflow uses github.ref_name as the branch, so we dispatch
    # on the target branch (not baseBranch). Inputs only has plan_file.
    result = server._github_request(
        "POST",
        f"/repos/{owner}/{repo}/actions/workflows/verify-completion.yaml/dispatches",
        {"ref": effective_branch, "inputs": inputs},
    )

    if result.get("ok") or result.get("status") == 204:
        return {
            "ok": True,
            "triggered": True,
            "repo": f"{owner}/{repo}",
            "branch": effective_branch,
            "next_steps": [
                f"The verification workflow is running on branch '{effective_branch}'",
                "Check GitHub Actions in the repository for workflow results",
                "Use workstream_get_status to see if the agent completes follow-up tasks",
            ],
        }

    result.setdefault("next_steps", [
        "Check that the verify-completion.yaml workflow exists in the repository",
        "Verify the GitHub token has 'actions:write' permission",
    ])
    return result

@mcp.tool()
def project_commit_plan(
    workstream_id: str,
    content: str,
    path: str = "",
    branch: str = "",
    commit_message: str = "",
    plans_dir: str = "",
) -> dict:
    """Commit a plan document to a branch via the GitHub Contents API.

    This creates or updates a file directly on GitHub without needing a
    local clone. Useful for creating planning documents that agents will
    reference during their work.

    If no path is provided, it defaults to the workstream's configured
    ``planningDocument``. If the workstream has none either, one is
    auto-generated as ``<plans_dir>/PLAN-YYYYMMDD-<slug>.md`` (``plans_dir``
    defaults to ``docs/plans``). When the workstream had no
    ``planningDocument`` configured, a successful commit also sets it to the
    resolved path, so ``project_read_plan`` and ``project_verify_branch`` find
    the document without a separate ``workstream_update_config`` call.

    A plan under the plan directory must start with the lifecycle front matter
    (status, created, closed, tracker) described in ``docs/plans/CLAUDE.md``.
    Content without it gets a ``status: proposed`` header dated today;
    content with a malformed header is refused. The plan directory is
    ``docs/plans`` — this repository's own layout — unless ``plans_dir`` names
    a different one, which lets a consumer repository whose plans live
    elsewhere get the same header management for its own directory.

    Args:
        workstream_id: Workstream with repo_url (from workstream_list).
        content: The markdown content of the plan document.
        path: File path in the repository. Defaults to the workstream's
            configured ``planningDocument``; auto-generated if that is
            also unset.
        branch: Branch to commit to (default: workstream's defaultBranch).
        commit_message: Git commit message (auto-generated if omitted).
        plans_dir: Directory that holds lifecycle-managed plans. Defaults to
            empty, meaning this repository's ``docs/plans``. A consumer whose
            plans live in a different directory passes it here so the
            auto-generated path lands there and the lifecycle header is
            applied and validated for that directory.

    Returns:
        Dictionary with commit SHA and file path on success.
    """
    server._require_scope("pipeline")
    err = server._check_length(content, "content", server.MAX_CONTENT_LEN)
    if err:
        return err
    err = server._check_short_strings(
        workstream_id=workstream_id, path=path, branch=branch,
        commit_message=commit_message, plans_dir=plans_dir,
    )
    if err:
        return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("project_commit_plan", workstream_id=workstream_id, path=path, branch=branch)

    ws = server._find_workstream(workstream_id)
    if ws is None:
        return {
            "ok": False,
            "error": f"Workstream '{workstream_id}' not found",
            "next_steps": ["Use workstream_list to find valid workstream IDs"],
        }

    # Archived workstreams are read-only. Committing a plan is a GitHub PUT
    # that mutates the archived round's branch, so it is refused here — the
    # archived-aware lookup above is for reads only. History and context stay
    # readable; unarchive the workstream first to commit to it.
    if ws.get("archived"):
        # Pass the already-resolved ``ws`` so the guard reads its archived flag
        # directly rather than re-fetching through _find_workstream, whose
        # second lookup could fail transiently and return None — read as "not
        # archived", letting the GitHub PUT mutate the frozen round.
        return server._archived_workstream_error(
            "commit a plan", workstream_id, ws=ws)
    # An explicit branch override is the branch the PUT commits to, so a live
    # workstream_id must not carry a commit onto another round's archived
    # branch in the same repository.
    if branch and branch != ws.get("defaultBranch"):
        archived_err = server._archived_branch_error(
            "commit a plan", ws.get("repoUrl", ""), branch)
        if archived_err:
            return archived_err

    server._set_github_org(ws)

    repo_url = ws.get("repoUrl")
    if not repo_url:
        return server._pipeline_error(workstream_id, "repo_url is not configured")

    owner_repo = server._extract_owner_repo(repo_url)
    if not owner_repo:
        return {
            "ok": False,
            "error": f"Cannot parse owner/repo from: {repo_url}",
            "next_steps": ["Use workstream_update_config to fix repo_url"],
        }

    owner, repo = owner_repo
    effective_branch = branch or ws.get("defaultBranch", "")
    if not effective_branch:
        return {
            "ok": False,
            "error": "No branch specified and workstream has no defaultBranch",
            "next_steps": ["Provide the branch parameter explicitly"],
        }

    # The plan directory defaults to this repository's docs/plans; a consumer
    # whose plans live elsewhere supplies its own, so the same lifecycle
    # header management applies there.
    effective_plans_dir = plans_dir.strip("/") or plan_front_matter.PLANS_DIR

    # Default to the workstream's configured planning document; only
    # auto-generate a new path when the workstream has neither.
    had_planning_document = bool(ws.get("planningDocument"))
    if not path:
        path = ws.get("planningDocument", "")
    if not path:
        date_str = server.datetime.now(server.timezone.utc).strftime("%Y%m%d")
        slug = (
            effective_branch
            .replace("/", "-")
            .replace("_", "-")
            .lower()[:40]
        )
        path = server.os.path.normpath(server.os.path.join(
            effective_plans_dir, f"PLAN-{date_str}-{slug}.md"))

    # Path traversal protection
    normalized = server.os.path.normpath(path)
    if normalized.startswith("..") or "/../" in path or path.startswith("/"):
        return {
            "ok": False,
            "error": "Invalid path: must be a relative path without '..' segments",
        }
    for prefix in server._SENSITIVE_PATH_PREFIXES:
        if normalized.startswith(prefix) or path.startswith(prefix):
            return {
                "ok": False,
                "error": f"Invalid path: cannot target '{prefix}' directory",
            }

    # A plan carries the lifecycle header the plan sweep reads: one is
    # added when the content has none, and a malformed one is refused.
    if plan_front_matter.is_plan_path(normalized, effective_plans_dir):
        today = server.datetime.now(server.timezone.utc).date()
        content, problems = plan_front_matter.with_header(content, today)
        if problems:
            return {
                "ok": False,
                "error": "Invalid plan front matter: " + "; ".join(problems),
                "next_steps": [
                    "Fix the header: status is one of "
                    + ", ".join(plan_front_matter.STATUSES)
                    + "; created is an ISO date; closed is an ISO date set exactly "
                    "when status is " + " or ".join(plan_front_matter.CLOSED_STATUSES)
                    + "; tracker is a list of "
                    "task ids. Or omit the header to have a 'proposed' one added",
                ],
            }

    if not commit_message:
        commit_message = f"Add plan document: {path}"

    # Check if file already exists (need current SHA for updates)
    existing = server._github_request(
        "GET",
        f"/repos/{owner}/{repo}/contents/{quote(path, safe='/')}?ref={quote(effective_branch, safe='/')}",
    )
    existing_sha = existing.get("sha")

    # Commit the file via Contents API (PUT)
    encoded_content = base64.b64encode(content.encode("utf-8")).decode("ascii")
    payload = {
        "message": commit_message,
        "content": encoded_content,
        "branch": effective_branch,
    }
    if existing_sha:
        payload["sha"] = existing_sha

    result = server._github_request(
        "PUT",
        f"/repos/{owner}/{repo}/contents/{quote(path, safe='/')}",
        payload,
    )

    if result.get("content"):
        commit_sha = result.get("commit", {}).get("sha", "")
        if not had_planning_document:
            server._controller_post(
                f"/api/workstreams/{quote(workstream_id, safe='')}/update",
                {"planningDocument": path},
            )
        return {
            "ok": True,
            "path": path,
            "branch": effective_branch,
            "commit_sha": commit_sha,
            "repo": f"{owner}/{repo}",
            "next_steps": [
                f"Plan committed to {path} on branch '{effective_branch}'",
                "Use workstream_submit_task to send an agent to work on the plan",
            ],
        }

    if not result.get("ok", True):
        result.setdefault("next_steps", [
            "Verify the branch exists on GitHub",
            "Check the GitHub token has 'contents:write' permission",
        ])
    return result

@mcp.tool()
def project_read_plan(
    workstream_id: str,
    path: str = "",
    branch: str = "",
) -> dict:
    """Read the planning document for a workstream (delegates to server.github_read_file).

    Looks up the workstream's configured ``planningDocument`` path and
    delegates to :func:`server.github_read_file` to fetch its content. The
    planning document path must be set via ``workstream_update_config``.

    Args:
        workstream_id: Workstream to read from (from workstream_list).
        path: Override for the planning document path. When omitted, the
            workstream's configured ``planningDocument`` path is used.
        branch: Branch to read from. Defaults to the workstream's
            ``defaultBranch``.

    Returns:
        Dictionary with file content, path, branch, sha, and repo.
    """
    server._require_scope("github")
    err = server._check_short_strings(
        workstream_id=workstream_id, path=path, branch=branch,
    )
    if err:
        return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("project_read_plan", workstream_id=workstream_id, path=path, branch=branch)

    ws = server._find_workstream(workstream_id)
    if ws is None:
        return {
            "ok": False,
            "error": f"Workstream '{workstream_id}' not found",
            "next_steps": ["Use workstream_list to find valid workstream IDs"],
        }

    effective_path = path or ws.get("planningDocument", "")
    if not effective_path:
        return {
            "ok": False,
            "error": "No planning document path configured for this workstream",
            "next_steps": [
                "Provide the path parameter explicitly",
                "Use workstream_update_config to set planning_document",
            ],
        }

    repo_url = ws.get("repoUrl", "")
    if not repo_url:
        return {
            "ok": False,
            "error": "No repository URL configured for this workstream",
            "next_steps": [
                "Use workstream_update_config to set repo_url",
            ],
        }

    effective_branch = branch or ws.get("defaultBranch", "")
    if not effective_branch:
        return {
            "ok": False,
            "error": "No branch configured for this workstream",
            "next_steps": [
                "Pass branch explicitly when calling project_read_plan",
                "Use workstream_update_config to set default_branch",
            ],
        }

    result = server.github_read_file(
        path=effective_path,
        repo_url=repo_url,
        branch=effective_branch,
        workstream_id=workstream_id,
    )

    if result.get("ok"):
        # Expose branch alongside ref for backward compatibility
        result.setdefault("branch", result.get("ref", effective_branch))
        result["next_steps"] = [
            "Use project_commit_plan to update this document",
            "Use workstream_submit_task to send an agent to work on the plan",
        ]
    else:
        result.setdefault("next_steps", [
            f"Verify the file exists at '{effective_path}'",
            "Use project_commit_plan to create the planning document first",
        ])
    return result
