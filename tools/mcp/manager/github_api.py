"""Self-contained GitHub API helpers for the AR Manager MCP server.

This module provides low-level GitHub request plumbing (proxy-only), a
GraphQL helper, and repo resolution utilities. It is intentionally free of
any imports from ``server.py`` to avoid circular dependencies — all
configuration (URLs, callbacks) is passed in via module-level
``configure()`` or as function arguments.

ar-manager does not hold a GitHub token. Every GitHub API call routes
through the controller's ``/api/github/proxy`` endpoint, which resolves
the per-org PAT from ``workstreams.yaml``.

Extracted from ``server.py`` to keep individual modules manageable.
"""

import base64
import contextvars
import fnmatch
import io
import json
import logging
import re
import sys
import time
import zipfile
import zlib
from typing import Optional
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen

# ---------------------------------------------------------------------------
# Module-level configuration — set by server.py at import time via configure()
# ---------------------------------------------------------------------------

_controller_url: str = ""

# Callbacks into server.py — set by configure() to avoid import-time coupling
_find_workstream_fn = None
_get_token_workstream_id_fn = None


def configure(controller_url: str,
              find_workstream, get_token_workstream_id) -> None:
    """Initialise module-level configuration.

    Called once by ``server.py`` after its own globals are ready.
    This avoids circular imports — no ``from server import ...`` needed.
    """
    global _controller_url
    global _find_workstream_fn, _get_token_workstream_id_fn
    _controller_url = controller_url
    _find_workstream_fn = find_workstream
    _get_token_workstream_id_fn = get_token_workstream_id


# Thread-local org context set by Tier 2 tools before calling _github_request
_current_github_org: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar(
    "_current_github_org", default=None,
)


# ---------------------------------------------------------------------------
# Request helpers
# ---------------------------------------------------------------------------


def _github_request(method: str, path: str, payload: dict = None,
                    timeout: int = 15) -> dict:
    """Make a GitHub API request via the controller's proxy endpoint.

    The controller resolves the GitHub token from its per-organization
    token map (``githubOrgs`` in ``workstreams.yaml``) using the ``org``
    query parameter derived from the caller's context
    (:data:`_current_github_org`).

    There is no direct-to-GitHub fallback. If the controller proxy is
    unreachable this returns an error dict — ar-manager deliberately does
    not hold a GitHub credential of its own, so every request must flow
    through the controller.

    Args:
        method: HTTP method (GET, POST, PUT, PATCH).
        path: GitHub API path (e.g., ``/repos/owner/repo/...``).
        payload: Optional dict to JSON-encode as the request body.
        timeout: Request timeout in seconds.

    Returns:
        Parsed JSON response, or a status dict for empty responses (204).
    """
    org = _current_github_org.get()

    result = _github_proxy_request(method, path, payload, org, timeout)
    if result is not None:
        return result

    return {
        "ok": False,
        "error": "GitHub API unavailable: controller proxy unreachable.",
        "next_steps": [
            "Ensure the FlowTree controller is running and reachable",
            "Check controller_health to verify connectivity",
        ],
    }


# How long to tell a caller to wait when GitHub refused for rate but sent no
# retry-after or reset time.
_DEFAULT_RATE_LIMIT_WAIT_SECONDS = 60


def _rate_limited_result(gh_status: int, gh_body, wrapper: dict) -> Optional[dict]:
    """Return a structured ``rate_limited`` result when GitHub refused for rate.

    GitHub signals a limit with HTTP 429, or with 403 and either
    ``x-ratelimit-remaining: 0`` or a message naming a rate limit (the
    secondary limit). The proxy envelope carries the headers as
    ``retryAfter``, ``rateLimitRemaining`` and ``rateLimitReset``. The wait is
    ``retry-after`` when given, else the seconds until the reset, else
    :data:`_DEFAULT_RATE_LIMIT_WAIT_SECONDS`.

    Args:
        gh_status: The HTTP status GitHub returned.
        gh_body: GitHub's response body.
        wrapper: The whole proxy envelope.

    Returns:
        ``{"ok": False, "rate_limited": True, "retry_after": N, "error": ...}``,
        or None when the response is not a rate-limit refusal.
    """
    message = gh_body.get("message", "") if isinstance(gh_body, dict) else ""
    exhausted = str(wrapper.get("rateLimitRemaining", "")) == "0"
    if not (gh_status == 429 or (gh_status == 403 and (
            exhausted or "rate limit" in message.lower()))):
        return None
    wait = None
    try:
        wait = int(wrapper["retryAfter"])
    except (KeyError, TypeError, ValueError):
        try:
            wait = max(1, int(wrapper["rateLimitReset"]) - int(time.time()))
        except (KeyError, TypeError, ValueError):
            wait = _DEFAULT_RATE_LIMIT_WAIT_SECONDS
    return {
        "ok": False,
        "rate_limited": True,
        "retry_after": wait,
        "status": gh_status,
        "error": (f"GitHub rate limit (HTTP {gh_status}{': ' + message if message else ''}). "
                  f"Wait {wait}s before retrying; retrying sooner extends the limit for "
                  "every caller sharing this credential."),
    }


# The fine-grained token permission each REST endpoint the tools call needs.
# Each entry is (methods, path pattern, endpoint as GitHub documents it,
# permission); the first entry whose method and pattern match is used. The
# path is matched without its query string. On a public repository GitHub
# answers most reads whatever the token grants, so a missing read permission
# shows only on a private repository.
_REPO = r"^/repos/[^/]+/[^/]+"
ENDPOINT_PERMISSIONS = (
    (("GET",), _REPO + r"/commits/[^/]+/check-runs$",
     "GET /repos/{owner}/{repo}/commits/{ref}/check-runs", "Checks: Read-only"),
    (("GET",), _REPO + r"/commits/[^/]+/status$",
     "GET /repos/{owner}/{repo}/commits/{ref}/status", "Commit statuses: Read-only"),
    (("GET",), _REPO + r"/actions/runs/\d+/jobs$",
     "GET /repos/{owner}/{repo}/actions/runs/{run_id}/jobs", "Actions: Read-only"),
    (("GET",), _REPO + r"/actions/(runs|workflows/[^/]+/runs)$",
     "GET /repos/{owner}/{repo}/actions/runs", "Actions: Read-only"),
    (("GET",), _REPO + r"/actions/.+$",
     "GET /repos/{owner}/{repo}/actions/...", "Actions: Read-only"),
    (("POST",), _REPO + r"/actions/.+$",
     "POST /repos/{owner}/{repo}/actions/...", "Actions: Read and write"),
    (("GET",), _REPO + r"/issues/\d+/comments$",
     "GET /repos/{owner}/{repo}/issues/{number}/comments",
     "Pull requests: Read-only (or Issues: Read-only)"),
    (("POST",), _REPO + r"/issues/\d+/comments$",
     "POST /repos/{owner}/{repo}/issues/{number}/comments",
     "Pull requests: Read and write (or Issues: Read and write)"),
    (("GET",), _REPO + r"/pulls(/.*)?$",
     "GET /repos/{owner}/{repo}/pulls/...", "Pull requests: Read-only"),
    (("POST", "PATCH", "PUT"), _REPO + r"/pulls(/.*)?$",
     "{method} /repos/{owner}/{repo}/pulls/...", "Pull requests: Read and write"),
    (("GET",), _REPO + r"/(branches/.+|rules/branches/.+)$",
     "GET /repos/{owner}/{repo}/branches/{branch}", "Metadata: Read-only"),
    (("GET",), _REPO + r"/contents/.*$",
     "GET /repos/{owner}/{repo}/contents/{path}", "Contents: Read-only"),
)


def required_permission(method: str, path: str) -> Optional[tuple]:
    """The endpoint and fine-grained token permission a REST request needs.

    Args:
        method: The HTTP method.
        path: The GitHub API path, with or without a query string.

    Returns:
        ``(endpoint, permission)`` from :data:`ENDPOINT_PERMISSIONS`, or
        ``None`` for a request the table does not cover.
    """
    bare = path.split("?", 1)[0]
    for methods, pattern, endpoint, permission in ENDPOINT_PERMISSIONS:
        if method.upper() in methods and re.match(pattern, bare):
            return endpoint.replace("{method}", method.upper()), permission
    return None


def permission_error(method: str, path: str, error: dict) -> dict:
    """Name the missing token permission in a GitHub ``403`` refusal.

    GitHub's own message ("Resource not accessible by personal access token")
    does not say which permission is missing. The proxy authenticates with
    one token per org (``githubOrgs`` in the controller's
    ``workstreams.yaml``), so a refusal is a setting of that token that has
    to be changed once; retrying cannot help. The returned dict keeps the
    caller's ``error`` text first and adds ``permission_error``,
    ``endpoint``, ``missing_permission`` and ``repository``.

    Args:
        method: The HTTP method of the refused request.
        path: The GitHub API path of the refused request.
        error: The ``{"ok": False, "error": ...}`` dict for the refusal.

    Returns:
        ``error`` extended with the permission it lacks, or unchanged when
        the endpoint is not in :data:`ENDPOINT_PERMISSIONS`.
    """
    needed = required_permission(method, path)
    if needed is None:
        return error
    endpoint, permission = needed
    parts = path.split("?", 1)[0].split("/")
    repository = "/".join(parts[2:4]) if len(parts) > 3 else ""
    owner = parts[2] if len(parts) > 2 else ""
    return dict(
        error,
        error=(f"{error['error']}. {endpoint} needs the fine-grained token "
               f"permission '{permission}' on {repository}; the controller's "
               f"GitHub token for org '{owner}' (githubOrgs in workstreams.yaml) "
               "does not grant it there. Grant it on that token once: retrying "
               "will not help."),
        permission_error=True,
        endpoint=endpoint,
        missing_permission=permission,
        repository=repository,
    )


def _github_proxy_request(method: str, path: str, payload: dict = None,
                          org: str = None, timeout: int = 15) -> Optional[dict]:
    """Route a GitHub API request through the controller's proxy.

    Returns:
        Parsed response dict, or None if the proxy is unreachable.
    """
    params = f"url={quote(path, safe='')}"
    if org:
        params += f"&org={quote(org, safe='')}"
    proxy_url = _controller_url.rstrip("/") + f"/api/github/proxy?{params}"

    data = json.dumps(payload).encode("utf-8") if payload else None
    req = Request(proxy_url, data=data, method=method)
    req.add_header("Accept", "application/json")
    if data:
        req.add_header("Content-Type", "application/json")

    print(f"ar-manager: {method} {path} (via controller proxy, org={org})",
          file=sys.stderr)
    try:
        with urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8")
            if not body:
                return {"ok": True, "status": 204}
            wrapper = json.loads(body)

        # The proxy wraps responses as {"status": N, "link": "...", "body": <json>}
        gh_status = wrapper.get("status", 0)
        gh_body = wrapper.get("body")

        limited = _rate_limited_result(gh_status, gh_body, wrapper)
        if limited:
            return limited
        if gh_status == 204 or (gh_body is None and gh_status < 400):
            return {"ok": True, "status": gh_status}
        if 200 <= gh_status < 300:
            # A body that is not UTF-8 (an artifact archive) arrives base64-encoded.
            if wrapper.get("encoding") == "base64" and isinstance(gh_body, str):
                return {"ok": True, "status": gh_status, "content_base64": gh_body}
            if isinstance(gh_body, (dict, list)):
                return gh_body
            # Endpoints that serve a document rather than a structure — Actions job
            # logs among them — come back as a string, which the caller still has to
            # be able to reach.
            if isinstance(gh_body, str):
                return {"ok": True, "status": gh_status, "text": gh_body}
        msg = gh_body.get("message", "") if isinstance(gh_body, dict) else ""
        error = {"ok": False,
                 "error": f"GitHub returned HTTP {gh_status}" + (f": {msg}" if msg else "")}
        if gh_status == 403:
            return permission_error(method, path, error)
        return error
    except HTTPError as e:
        try:
            err_body = e.read().decode("utf-8")
            err_json = json.loads(err_body)
            msg = err_json.get("error", f"Controller returned HTTP {e.code}")
        except Exception:
            msg = f"Controller returned HTTP {e.code}"
        print(f"ar-manager: controller proxy error: {msg}", file=sys.stderr)
        return {"ok": False, "error": msg}
    except (URLError, OSError, TimeoutError) as e:
        print(f"ar-manager: controller proxy unreachable: {e}", file=sys.stderr)
        return None
    except Exception as e:
        logging.getLogger("ar-manager").error("GitHub proxy %s %s: %s", method, path, e)
        return None


def _github_graphql_request(query: str, variables: dict) -> dict:
    """Execute a GitHub GraphQL query via the controller proxy.

    Args:
        query: The GraphQL query string.
        variables: Variables to pass with the query.

    Returns:
        Parsed JSON response dict, or an error dict with ``ok=False``.
    """
    return _github_request("POST", "/graphql", {"query": query, "variables": variables})


# ---------------------------------------------------------------------------
# GitHub org / repo resolution
# ---------------------------------------------------------------------------


def _set_github_org(ws: dict) -> None:
    """Set the GitHub org context from a workstream for token routing.

    Uses the explicit ``githubOrg`` field if configured, otherwise
    extracts the org from the repository URL.
    """
    org = ws.get("githubOrg")
    if not org:
        owner_repo = _extract_owner_repo(ws.get("repoUrl", ""))
        if owner_repo:
            org = owner_repo[0]
    _current_github_org.set(org)


_GITHUB_URL = re.compile(
    r"^(?:(?:(?:git\+)?(?:https?|ssh)://|git://)(?:[^@/:]+(?::[^@/]*)?@)?"
    r"(?:www\.)?github\.com(?::\d+)?/"
    r"|(?:[^@/:]+@)?(?:www\.)?github\.com/"
    r"|(?:[^@/:]+@)?github\.com:)"
    r"([^/?#]+)/([^/?#]+?)(?:\.git)?/?$",
    re.IGNORECASE)
"""A GitHub repository URL, anchored on its host: HTTPS, ``ssh://``/``git://``
(optionally ``git+``-prefixed), a bare ``github.com/owner/repo`` with no
scheme, or the scp-style ``git@github.com:owner/repo`` form.

The path must be exactly ``owner/repo``, optionally followed by ``.git`` and a
trailing slash. A deeper path (``/pull/42``), a query or a fragment is not a
repository URL and does not match.

A password (``user:pw@``) or a port is accepted only after a scheme. Without
one, git reads any colon before the first slash as scp-style ``host:path``, so
``evil.example:x@github.com/org/repo`` names host ``evil.example`` and must not
be taken for a GitHub URL."""


def _extract_owner_repo(repo_url: str) -> Optional[tuple]:
    """Extract (owner, repo) from a GitHub URL.

    Handles HTTPS URLs (``https://github.com/owner/repo.git``), ``ssh://``
    URLs, scheme-less ``github.com/owner/repo`` and scp-style SSH URLs
    (``git@github.com:owner/repo.git``). The host
    itself must be ``github.com``: a URL on another host that merely contains
    ``github.com/`` in its path (a mirror, a proxy) is not a GitHub URL.
    The path must name the repository and nothing else: a pull request or
    file URL, or one carrying a query or fragment, parses to ``None``.

    Returns:
        Tuple of (owner, repo) or None if parsing fails.
    """
    if not repo_url:
        return None
    m = _GITHUB_URL.match(repo_url.strip())
    if not m:
        return None
    name = m.group(2).removesuffix(".git")
    return (m.group(1), name) if name else None


def _parse_github_remote(url: str) -> Optional[tuple[str, str]]:
    """Parse owner and repo from a GitHub remote URL.

    Supports ``git@github.com:owner/repo.git`` and
    ``https://github.com/owner/repo.git`` formats.

    Returns (owner, repo) or None if the URL cannot be parsed.
    """
    m = re.search(r"[:/]([^/:]+)/([^/]+?)(?:\.git)?$", url)
    return (m.group(1), m.group(2)) if m else None


def _detect_local_github_repo() -> Optional[tuple[str, str, str]]:
    """Detect the GitHub owner, repo, and current branch from the local git
    working directory.

    Returns (owner, repo, branch) or None if detection fails.
    """
    try:
        import subprocess
        remote = subprocess.check_output(
            ["git", "remote", "get-url", "origin"],
            stderr=subprocess.DEVNULL, timeout=5,
        ).decode().strip()
        parsed = _parse_github_remote(remote)
        if not parsed:
            return None
        branch = subprocess.check_output(
            ["git", "rev-parse", "--abbrev-ref", "HEAD"],
            stderr=subprocess.DEVNULL, timeout=5,
        ).decode().strip()
        return parsed[0], parsed[1], branch
    except Exception:
        return None


# Default-branch lookups are cached because they change almost never and are
# consulted on every branch-narrative call. Only successful lookups are cached:
# caching a failure would pin an incorrect fallback for the whole TTL after a
# transient proxy outage.
_DEFAULT_BRANCH_TTL = 300.0
_default_branch_cache: dict = {}


def default_branch(owner: str, repo: str, fallback: str = "master") -> str:
    """Return the branch GitHub reports as the repository's default.

    Callers that have a workstream should prefer its ``baseBranch``; this is
    for the paths where no workstream supplies one. Assuming ``master`` there
    is wrong for any repository that defaults to ``main`` — the Compare API
    call built from it 404s, and the caller reports "no commits" rather than
    the real history.

    Args:
        owner: GitHub owner or organization.
        repo: Repository name.
        fallback: Branch to assume when the lookup cannot be completed.

    Returns:
        The default branch name, or *fallback* when GitHub cannot be reached
        or does not report one.
    """
    key = (owner, repo)
    cached = _default_branch_cache.get(key)
    if cached and cached[1] > time.monotonic():
        return cached[0]

    result = _github_request("GET", f"/repos/{owner}/{repo}")
    branch = result.get("default_branch") if isinstance(result, dict) else None
    if not branch:
        logging.getLogger("ar-manager").warning(
            "Could not resolve default branch for %s/%s; assuming %s",
            owner, repo, fallback)
        return fallback

    _default_branch_cache[key] = (branch, time.monotonic() + _DEFAULT_BRANCH_TTL)
    return branch


def _resolve_github_repo(workstream_id: str = "", branch: str = "",
                         owner: str = "", repo: str = "") -> tuple[str, str, str, Optional[dict]]:
    """Resolve GitHub owner, repo, and branch with the following precedence:

    1. Explicit ``owner`` and ``repo`` (both must be set). The caller
       provided them out-of-band; ar-manager must enforce the workspace
       scope gate via :func:`_require_org_in_scope` *before* calling this
       resolver. The org is recorded in :data:`_current_github_org` so
       subsequent :func:`_github_request` calls route the proxy correctly.
    2. Workstream context — either the explicit ``workstream_id``
       argument or the one embedded in a temporary job token. When set,
       the workstream's ``repoUrl`` supplies (owner, repo) and the
       default branch feeds ``branch``. A caller-supplied ``branch`` that
       points to a *different* local checkout takes over via local-git
       detection (preserves the dev-mode workflow).
    3. Local-git detection. Intended for interactive sessions where the
       MCP server runs directly against the developer's checkout. Not
       relevant inside the ar-manager HTTP deployment (which has no
       meaningful working tree), but useful in a local REPL.
    4. Error.

    Returns (owner, repo, branch, error_dict_or_None).
    """
    # 1. Explicit owner/repo wins — scope has already been checked upstream.
    if owner and repo:
        _current_github_org.set(owner)
        return owner, repo, branch, None
    if owner or repo:
        # Partial input is ambiguous — neither the workstream path nor the
        # local-git path can compensate for a missing half.
        return "", "", branch, {
            "ok": False,
            "error": "org and repo must be supplied together",
        }

    effective_ws = workstream_id or (_get_token_workstream_id_fn() if _get_token_workstream_id_fn else "") or ""

    ws = _find_workstream_fn(effective_ws) if (_find_workstream_fn and effective_ws) else None

    if ws is not None:
        repo_url = ws.get("repoUrl", "")
        parsed = _parse_github_remote(repo_url) if repo_url else None

        if parsed:
            ws_owner, ws_repo = parsed
            effective_branch = branch or ws.get("defaultBranch", "")

            if branch:
                local = _detect_local_github_repo()
                if local and (local[0], local[1]) != (ws_owner, ws_repo):
                    _current_github_org.set(local[0])
                    return local[0], local[1], branch, None

            _set_github_org(ws)
            return ws_owner, ws_repo, effective_branch, None

    # Workstream lookup failed or has no repoUrl — try local git
    local = _detect_local_github_repo()
    if local:
        effective_branch = branch or local[2]
        _current_github_org.set(local[0])
        return local[0], local[1], effective_branch, None

    if not effective_ws:
        return "", "", branch, {"ok": False,
                                "error": ("workstream_id is required, or pass an explicit"
                                          " owner and repo; no local git repo detected")}

    return "", "", branch, {"ok": False,
                            "error": f"Workstream '{effective_ws}' not found and no local git repo detected"}


# ---------------------------------------------------------------------------
# GitHub Actions — workflow run search and status
# ---------------------------------------------------------------------------


def _shape_workflow_run(run: dict) -> dict:
    """Reduce a raw GitHub workflow-run object to the fields callers need.

    Args:
        run: A raw workflow-run object from the GitHub Actions API.

    Returns:
        A flat dict with the run's identity, trigger, and outcome fields.
    """
    return {
        "run_id": run.get("id"),
        "name": run.get("name", ""),
        "display_title": run.get("display_title", ""),
        "workflow_id": run.get("workflow_id"),
        "event": run.get("event", ""),
        "status": run.get("status", ""),
        "conclusion": run.get("conclusion"),
        "head_branch": run.get("head_branch", ""),
        "head_sha": run.get("head_sha", ""),
        "run_number": run.get("run_number"),
        "run_attempt": run.get("run_attempt"),
        "created_at": run.get("created_at", ""),
        "updated_at": run.get("updated_at", ""),
        "html_url": run.get("html_url", ""),
    }


def _shape_job(job: dict) -> dict:
    """Reduce a raw GitHub Actions job object to a diagnostic summary.

    Only the steps that failed are retained, since those are what a caller
    diagnosing a CI failure needs to see.

    Args:
        job: A raw job object from the GitHub Actions API.

    Returns:
        A flat dict describing the job and its failed steps.
    """
    failed_steps = [
        {
            "name": step.get("name", ""),
            "number": step.get("number"),
            "conclusion": step.get("conclusion"),
        }
        for step in (job.get("steps") or [])
        if step.get("conclusion") == "failure"
    ]
    return {
        "job_id": job.get("id"),
        "name": job.get("name", ""),
        "status": job.get("status", ""),
        "conclusion": job.get("conclusion"),
        "started_at": job.get("started_at"),
        "completed_at": job.get("completed_at"),
        "html_url": job.get("html_url", ""),
        "failed_steps": failed_steps,
    }


def list_workflow_runs(owner: str, repo: str, workflow: str = "",
                       branch: str = "", event: str = "", status: str = "",
                       actor: str = "", limit: int = 20) -> dict:
    """List GitHub Actions workflow runs for a repository.

    When ``workflow`` is given the workflow-scoped endpoint is used
    (runs of that single workflow); otherwise runs across all workflows
    are returned. All filters map directly onto the GitHub Actions API's
    query parameters.

    Args:
        owner: Repository owner (org or user).
        repo: Repository name.
        workflow: Workflow file name (e.g. ``analysis.yaml``) or numeric
            workflow id. Empty means all workflows.
        branch: Filter by head branch. Empty means any branch.
        event: Filter by triggering event (``push``, ``pull_request``,
            ``workflow_dispatch``, ``schedule``, ...). Empty means any.
        status: Filter by status or conclusion (``queued``,
            ``in_progress``, ``completed``, ``success``, ``failure``,
            ``cancelled``, ``timed_out``, ...). Empty means any.
        actor: Filter by the login that triggered the run. Empty means any.
        limit: Maximum number of runs to return (1-100).

    Returns:
        dict with ok=True, total_count (GitHub's count of all matches),
        returned (number in this response), and a workflow_runs list; or
        an ok=False error dict.
    """
    per_page = max(1, min(int(limit or 20), 100))
    params = [f"per_page={per_page}"]
    if branch:
        params.append(f"branch={quote(branch, safe='')}")
    if event:
        params.append(f"event={quote(event, safe='')}")
    if status:
        params.append(f"status={quote(status, safe='')}")
    if actor:
        params.append(f"actor={quote(actor, safe='')}")
    query = "&".join(params)

    if workflow:
        path = (f"/repos/{owner}/{repo}/actions/workflows/"
                f"{quote(str(workflow), safe='')}/runs?{query}")
    else:
        path = f"/repos/{owner}/{repo}/actions/runs?{query}"

    result = _github_request("GET", path)
    if isinstance(result, dict) and result.get("ok") is False:
        return result
    if not isinstance(result, dict):
        return {"ok": False, "error": "Unexpected response listing workflow runs"}

    runs = [_shape_workflow_run(run) for run in result.get("workflow_runs", [])]
    return {
        "ok": True,
        "total_count": result.get("total_count", len(runs)),
        "returned": len(runs),
        "workflow_runs": runs,
    }


def get_job_logs(owner: str, repo: str, job_id: int,
                 tail_lines: int = 200, grep: str = "") -> dict:
    """Fetch the log of a single workflow job.

    The failure summary a test job prints names the tests that failed but not
    what they were doing, so diagnosing one from the API alone is not possible
    without the log itself. GitHub serves it as plain text, by way of a
    redirect to storage, rather than as JSON.

    Logs run to megabytes, so the whole of one is rarely what a caller wants
    and never what should be returned by default: ``tail_lines`` keeps the end,
    which is where a failure is reported, and ``grep`` narrows to the lines that
    match before the tail is taken.

    Args:
        owner: Repository owner (org or user).
        repo: Repository name.
        job_id: The numeric job id, as reported by ``get_workflow_run_status``.
        tail_lines: Number of lines to return from the end; 0 returns all.
            Must not be negative — a negative slice would drop lines from the
            front, which is the opposite of what a tail is for.
        grep: Optional regular expression; only matching lines are considered.

    Returns:
        dict with ok=True, ``lines``, ``returned``, ``total_lines`` and
        ``truncated``; or an ok=False error dict.
    """
    if tail_lines < 0:
        return {"ok": False,
                "error": f"tail_lines must be 0 or greater (got {tail_lines})"}

    result = _github_request(
        "GET", f"/repos/{owner}/{repo}/actions/jobs/{job_id}/logs", timeout=60)

    if isinstance(result, dict) and result.get("ok") is False:
        return result
    if not isinstance(result, dict) or "text" not in result:
        return {
            "ok": False,
            "error": "Job logs were not returned as text",
            "next_steps": [
                "Confirm the controller proxy forwards non-JSON bodies",
                "Confirm the org's GitHub token grants Actions: read",
            ],
        }

    lines = result["text"].splitlines()
    total = len(lines)

    if grep:
        try:
            pattern = re.compile(grep)
        except re.error as e:
            return {"ok": False, "error": f"Invalid grep pattern: {e}"}
        lines = [line for line in lines if pattern.search(line)]

    matched = len(lines)
    if tail_lines and matched > tail_lines:
        lines = lines[-tail_lines:]

    return {
        "ok": True,
        "job_id": job_id,
        "lines": lines,
        "returned": len(lines),
        "matched_lines": matched,
        "total_lines": total,
        "truncated": len(lines) < matched,
    }


# Member names listed for an artifact archive; a larger archive reports the count.
_ARTIFACT_MEMBER_LIST_LIMIT = 200

# GitHub paginates the run-artifacts listing at 100 per page. Pages are
# requested until the run's reported total is collected, bounded so a
# surprising total cannot loop without end.
_ARTIFACT_LISTING_PAGE_SIZE = 100
_ARTIFACT_LISTING_MAX_PAGES = 50


def _list_run_artifacts(owner: str, repo: str, run_id: int) -> dict:
    """Collect every artifact of a run, following the listing's pagination.

    The artifacts endpoint returns at most ``_ARTIFACT_LISTING_PAGE_SIZE``
    records per page, so a single request silently omits a run's later
    artifacts; pages are fetched until the reported ``total_count`` is reached.

    Returns:
        dict with ok=True and ``artifacts`` (raw records) and ``total_count``;
        or an ok=False error dict when a page request fails.
    """
    collected = []
    total_count = 0
    for page in range(1, _ARTIFACT_LISTING_MAX_PAGES + 1):
        listing = _github_request(
            "GET", f"/repos/{owner}/{repo}/actions/runs/{run_id}/artifacts"
                   f"?per_page={_ARTIFACT_LISTING_PAGE_SIZE}&page={page}")
        if isinstance(listing, dict) and listing.get("ok") is False:
            return listing
        if not isinstance(listing, dict):
            return {"ok": False, "error": "Unexpected response listing run artifacts"}
        total_count = listing.get("total_count", total_count)
        page_artifacts = listing.get("artifacts", [])
        collected.extend(page_artifacts)
        if not page_artifacts or len(collected) >= total_count:
            break
    return {"ok": True, "artifacts": collected, "total_count": total_count}


def _shape_artifact(artifact: dict) -> dict:
    """Reduce a GitHub artifact record to the fields a caller chooses by."""
    return {
        "id": artifact.get("id"),
        "name": artifact.get("name", ""),
        "size_in_bytes": artifact.get("size_in_bytes", 0),
        "expired": bool(artifact.get("expired", False)),
        "created_at": artifact.get("created_at", ""),
    }


def _select_by_name(names: list, pattern: str) -> list:
    """Return the names equal to ``pattern``, else those matching it as a glob.

    A member of an archive is also matched by its base name, so
    ``hs_err_pid12.log`` finds ``hs_err/hs_err_pid12.log``.
    """
    exact = [n for n in names if n == pattern or n.rsplit("/", 1)[-1] == pattern]
    if exact:
        return exact
    return [n for n in names
            if fnmatch.fnmatchcase(n, pattern)
            or fnmatch.fnmatchcase(n.rsplit("/", 1)[-1], pattern)]


def _read_members(archive: zipfile.ZipFile, members: list, budget: int) -> tuple[list, bool]:
    """Read the named archive members as text, at most ``budget`` bytes in total.

    Each member is decompressed as a stream and read no further than the bytes
    left in the budget, so the cap bounds what is decompressed, not only what is
    returned: an archive whose members expand to gigabytes costs ``budget``.
    A member holding a NUL byte is reported as binary, without content. A member
    that cannot be decompressed — encrypted, an unsupported compression method,
    or corrupt data — is reported with an ``error`` rather than aborting the read
    of the remaining members.

    Returns:
        (files, truncated) — one dict per member, and whether any member was cut
        short, left out because the budget ran out, or failed to decompress.
    """
    files = []
    truncated = False
    remaining = budget
    for info in members:
        entry = {"path": info.filename, "size": info.file_size}
        if remaining <= 0:
            entry["omitted"] = True
            truncated = True
            files.append(entry)
            continue
        try:
            with archive.open(info) as stream:
                data = stream.read(remaining)
        except (RuntimeError, NotImplementedError, zlib.error,
                zipfile.BadZipFile, EOFError) as e:
            entry["error"] = str(e) or e.__class__.__name__
            truncated = True
            files.append(entry)
            continue
        remaining -= len(data)
        entry["returned_bytes"] = len(data)
        entry["truncated"] = len(data) < info.file_size
        truncated = truncated or entry["truncated"]
        if b"\x00" in data:
            entry["binary"] = True
        else:
            entry["content"] = data.decode("utf-8", errors="replace")
        files.append(entry)
    return files, truncated


def get_run_artifacts(owner: str, repo: str, run_id: int, artifact: str = "",
                      file: str = "", max_bytes: int = 262_144,
                      archive_limit: int = 1_048_576,
                      extract_limit: int = 1_048_576) -> dict:
    """List a workflow run's artifacts, or fetch one and read files inside it.

    GitHub serves an artifact only as a zip archive, by way of a redirect to
    storage; the controller's proxy follows the redirect and returns the bytes
    base64-encoded. The archive is opened in memory and its members are read
    under ``max_bytes``.

    Args:
        owner: Repository owner (org or user).
        repo: Repository name.
        run_id: The numeric workflow run id.
        artifact: Artifact name, or a glob such as ``crash-reports-*`` that must
            match exactly one artifact. Empty lists the run's artifacts.
        file: Member path, base name or glob within the archive. Empty reads
            every member.
        max_bytes: Total bytes of member content to return. Clamped to
            ``extract_limit``.
        archive_limit: Largest archive, in bytes, that is downloaded.
        extract_limit: Upper bound on ``max_bytes``.

    Returns:
        dict with ok=True and ``artifacts`` (listing) or ``artifact``,
        ``members``, ``files`` and ``truncated`` (fetch); or an ok=False error.
    """
    if max_bytes <= 0:
        return {"ok": False, "error": f"max_bytes must be positive (got {max_bytes})"}
    budget = min(max_bytes, extract_limit)

    listing = _list_run_artifacts(owner, repo, run_id)
    if listing.get("ok") is False:
        return listing
    artifacts = [_shape_artifact(a) for a in listing["artifacts"]]
    total_count = listing.get("total_count", len(artifacts))

    if not artifact:
        return {"ok": True, "run_id": run_id,
                "total_count": total_count,
                "artifacts": artifacts}

    by_name = {a["name"]: a for a in artifacts}
    matched = _select_by_name(list(by_name), artifact)
    if len(matched) != 1:
        return {"ok": False,
                "error": (f"Artifact '{artifact}' matched {len(matched)} artifacts of run "
                          f"{run_id}; name exactly one"),
                "matches": matched, "available": sorted(by_name)}
    chosen = by_name[matched[0]]
    if chosen["expired"]:
        return {"ok": False, "error": f"Artifact '{chosen['name']}' has expired",
                "artifact": chosen}
    if chosen["size_in_bytes"] > archive_limit:
        return {"ok": False,
                "error": (f"Artifact '{chosen['name']}' is {chosen['size_in_bytes']:,} "
                          f"bytes, which exceeds the {archive_limit:,} byte download limit"),
                "artifact": chosen}

    download = _github_request(
        "GET", f"/repos/{owner}/{repo}/actions/artifacts/{chosen['id']}/zip", timeout=60)
    if isinstance(download, dict) and download.get("ok") is False:
        return download
    if isinstance(download, dict) and "content_base64" in download:
        raw = base64.b64decode(download["content_base64"])
    elif isinstance(download, dict) and "text" in download:
        raw = download["text"].encode("utf-8")
    else:
        return {"ok": False, "error": "Artifact archive was not returned by the proxy",
                "next_steps": ["Confirm the controller proxy forwards binary bodies"]}
    if len(raw) > archive_limit:
        return {"ok": False,
                "error": f"Artifact archive is {len(raw):,} bytes, over the download limit",
                "artifact": chosen}

    try:
        archive = zipfile.ZipFile(io.BytesIO(raw))
    except zipfile.BadZipFile as e:
        return {"ok": False, "error": f"Artifact is not a readable zip archive: {e}",
                "artifact": chosen}
    with archive:
        infos = [i for i in archive.infolist() if not i.is_dir()]
        names = [i.filename for i in infos]
        selected = names if not file else _select_by_name(names, file)
        if not selected:
            return {"ok": False,
                    "error": f"No file matching '{file}' in artifact '{chosen['name']}'",
                    "members": names[:_ARTIFACT_MEMBER_LIST_LIMIT]}
        wanted = set(selected)
        files, truncated = _read_members(
            archive, [i for i in infos if i.filename in wanted], budget)

    return {
        "ok": True,
        "run_id": run_id,
        "artifact": chosen,
        "member_count": len(infos),
        "members": [{"path": i.filename, "size": i.file_size}
                    for i in infos[:_ARTIFACT_MEMBER_LIST_LIMIT]],
        "max_bytes": budget,
        "files": files,
        "truncated": truncated,
    }


def get_workflow_run_status(owner: str, repo: str, run_id: int,
                            attempt: int = 0) -> dict:
    """Fetch a single workflow run together with its jobs and failed steps.

    By default the run is read as its latest attempt left it: GitHub's
    ``runs/{id}/jobs`` endpoint applies ``filter=latest``. A re-run of failed
    jobs replaces their entries there, so a failure that a retry overwrote is
    only reachable through ``runs/{id}/attempts/{n}/jobs``, which is what an
    explicit ``attempt`` reads. The job ids returned for an earlier attempt
    are ordinary job ids that ``get_job_logs`` can read.

    Args:
        owner: Repository owner (org or user).
        repo: Repository name.
        run_id: The numeric workflow run id.
        attempt: The 1-based run attempt to read. 0 (the default) reads the
            latest attempt, exactly as before attempts were selectable.

    Returns:
        dict with ok=True, a shaped ``run``, a ``jobs`` list (each with its
        failed_steps), a ``summary`` (total/failed job counts and the
        attempt's status/conclusion), ``attempt`` (the attempt read) and
        ``attempts`` (how many attempts the run has); or an ok=False error
        dict, including when ``attempt`` names an attempt the run does not
        have.
    """
    if attempt < 0:
        return {"ok": False, "error": "attempt must be 1 or more (0 = latest)"}

    run_result = _github_request(
        "GET", f"/repos/{owner}/{repo}/actions/runs/{run_id}")
    if isinstance(run_result, dict) and run_result.get("ok") is False:
        return run_result
    if not isinstance(run_result, dict):
        return {"ok": False, "error": "Unexpected response fetching workflow run"}

    attempts = run_result.get("run_attempt") or 1
    if attempt > attempts:
        return {
            "ok": False,
            "error": (f"Run {run_id} has {attempts} attempt(s); "
                      f"attempt {attempt} does not exist"),
            "attempts": attempts,
        }

    if attempt:
        attempt_result = _github_request(
            "GET",
            f"/repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt}")
        if isinstance(attempt_result, dict) and attempt_result.get("ok") is False:
            return attempt_result
        if not isinstance(attempt_result, dict):
            return {"ok": False,
                    "error": "Unexpected response fetching run attempt"}
        run_result = attempt_result
        jobs_result = _github_request(
            "GET", f"/repos/{owner}/{repo}/actions/runs/{run_id}"
                   f"/attempts/{attempt}/jobs?per_page=100")
        if isinstance(jobs_result, dict) and jobs_result.get("ok") is False:
            return jobs_result
    else:
        jobs_result = _github_request(
            "GET", f"/repos/{owner}/{repo}/actions/runs/{run_id}/jobs?per_page=100")

    jobs = []
    failed_jobs = 0
    if isinstance(jobs_result, dict) and jobs_result.get("ok") is not False:
        for job in jobs_result.get("jobs", []):
            shaped = _shape_job(job)
            if shaped["conclusion"] == "failure":
                failed_jobs += 1
            jobs.append(shaped)

    run = _shape_workflow_run(run_result)
    run["run_started_at"] = run_result.get("run_started_at", "")

    return {
        "ok": True,
        "run": run,
        "jobs": jobs,
        "attempt": attempt or attempts,
        "attempts": attempts,
        "summary": {
            "total_jobs": len(jobs),
            "failed_jobs": failed_jobs,
            "status": run_result.get("status", ""),
            "conclusion": run_result.get("conclusion"),
        },
    }


# ---------------------------------------------------------------------------
# GitHub Copilot review availability
# ---------------------------------------------------------------------------

# When the account that requested a Copilot code review has no remaining quota,
# GitHub does not run a review. It posts the refusal AS a pull-request review
# whose body reads, verbatim, "Copilot was unable to review this pull request
# because the user who requested the review has insufficient remaining quota."
# That review carries no verdict a caller should act on — it is a refusal, not a
# review — so callers detect it and treat the Copilot layer as unavailable
# rather than reviewed. The markers below are matched case-insensitively and are
# deliberately broad enough to also catch GitHub's "reached their quota" / "quota
# limit" phrasings of the same refusal.
COPILOT_QUOTA_MARKERS = (
    "insufficient remaining quota",
    "reached their quota",
    "quota limit",
)


def is_copilot_quota_notice(body: str) -> bool:
    """True when a review body is GitHub Copilot's out-of-quota refusal.

    A quota refusal is posted as an ordinary review body but is not a review:
    it means Copilot never ran. Detecting it lets the pipeline surface the gap
    instead of letting a no-op stand in for a review, and lets a requester stop
    waiting for a review that will not come.

    Args:
        body: The review body text.

    Returns:
        True when ``body`` is Copilot's "unable to review ... quota" refusal.
    """
    if not isinstance(body, str) or not body:
        return False
    lowered = body.lower()
    if "unable to review" not in lowered:
        return False
    return any(marker in lowered for marker in COPILOT_QUOTA_MARKERS)


def latest_copilot_quota_notice(reviews, is_copilot_login,
                                exclude_ids=()) -> Optional[dict]:
    """Return the most recent Copilot review when it is an out-of-quota refusal.

    Scans ``reviews`` for those authored by Copilot (per ``is_copilot_login``),
    takes the one submitted most recently, and returns it only when its body is
    a quota refusal (:func:`is_copilot_quota_notice`). Returns ``None`` when
    Copilot has no review on the pull request or its latest review is a real
    one — i.e. Copilot is available.

    Args:
        reviews: A list of review dicts as returned by the GitHub reviews
            endpoint (each with ``user``, ``submitted_at``, ``body``).
        is_copilot_login: Predicate taking a login string and returning True
            when it identifies the Copilot reviewer bot.
        exclude_ids: Review ids to ignore. A caller that has just requested a
            review passes the ids that existed before its request, so a quota
            notice left by an earlier attempt is not mistaken for a refusal of
            the new one.

    Returns:
        The quota-notice review dict, or ``None``.
    """
    if not isinstance(reviews, list):
        return None

    def _login(review: dict) -> str:
        # github_pr_reviews shapes ``user`` to the login string; the raw REST
        # review object nests it as ``user.login``. Accept either form.
        user = review.get("user")
        if isinstance(user, dict):
            return user.get("login", "") or ""
        return user or ""

    copilot_reviews = [
        r for r in reviews
        if isinstance(r, dict) and is_copilot_login(_login(r))
        and r.get("id") not in exclude_ids
    ]
    if not copilot_reviews:
        return None
    latest = max(copilot_reviews, key=lambda r: r.get("submitted_at") or "")
    if is_copilot_quota_notice(latest.get("body", "")):
        return latest
    return None
