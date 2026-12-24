"""
Workspace-to-workstream resolution, scoped filtering, and dispatch gating.

This module maintains a short-lived in-process cache of the controller's
workstream list and exposes helpers that map workstream IDs to Slack workspace
IDs, check whether the current request's token is scoped to a given workspace,
and decide whether a workstream is dispatch-capable.

Cache design
------------
Both :data:`_workspace_map_cache` and :data:`_dispatch_capable_cache` hold the
last fetch from ``/api/workstreams``.  They refresh when the cached result is
older than :data:`~config.WORKSPACE_CACHE_TTL` seconds or when an expected key
is absent (handles a just-registered workstream).  The network fetch happens
*outside* the lock; only the dict write is protected, so concurrent callers do
not serialize behind a single slow I/O.

Dependency notes
----------------
This module imports from :mod:`auth` at the module level.  :mod:`auth` in turn
imports from this module inside :meth:`BearerAuthMiddleware.__call__` — a
deferred import to break the cycle.  The static import direction at load time
is ``workspace_map → auth``, which is acyclic.

``_extract_owner_repo`` is imported from :mod:`github_api` at module level.
:mod:`github_api` never imports :mod:`workspace_map`, so there is no cycle.

Extracted from server.py to keep individual modules manageable.
"""

import threading
import time
from typing import Optional

from config import WORKSPACE_CACHE_TTL
from controller_client import _controller_get
from auth import (
    _get_workspace_scopes,
    _is_workspace_allowed,
    _require_workspace,
    _get_token_workstream_id,
)
from github_api import _extract_owner_repo

# ---------------------------------------------------------------------------
# Workspace-map cache
# ---------------------------------------------------------------------------
# Short-lived cache of the workstream → workspace mapping. Each entry holds
# the mapping plus its fetch timestamp. Refreshed whenever the last fetch is
# older than WORKSPACE_CACHE_TTL seconds. Controller is local so hitting
# /api/workstreams is cheap, but refetching on every tool invocation adds
# avoidable latency to short read tools.

_workspace_map_cache: dict = {
    "map": None, "org_map": None, "dependent_org_map": None,
    "fetched": 0.0, "fetch_ok_ever": False,
}
_workspace_map_lock = threading.Lock()


def _build_maps_from_workstreams(entries: list) -> tuple:
    """Build ``(workstream_id → workspace_id, org_name → set(workspace_ids),
    dependent_org_name → set(workspace_ids))`` from a workstream list.

    Workstreams whose ``repoUrl`` cannot be parsed as a GitHub URL contribute
    nothing to the org map.  An org may appear in multiple workspaces; the org
    map tracks the full set so ambiguity can be detected by
    :func:`_require_org_in_scope` rather than silently resolved. GitHub org
    names are case-insensitive, so both org maps are keyed by the lower-cased
    name; :func:`_workspaces_for_org` looks it up the same way.

    The dependent org map records the orgs a workstream names only in its
    ``dependentRepos``. It is kept apart from the org map so that naming a
    dependency neither grants nor disturbs direct-org addressing; it is read
    only by :func:`_workspaces_naming_org`.
    """
    ws_map: dict = {}
    org_map: dict = {}
    dependent_org_map: dict = {}
    if not isinstance(entries, list):
        return ws_map, org_map, dependent_org_map
    for ws in entries:
        if not isinstance(ws, dict):
            continue
        wid = ws.get("workstreamId")
        # Prefer the new workspaceId field; fall back to the legacy alias
        # so we stay compatible with older controllers that still emit
        # only slackWorkspaceId on the workstream list.
        workspace_id = ws.get("workspaceId") or ws.get("slackWorkspaceId")
        if wid:
            ws_map[wid] = workspace_id
        org = _extract_owner_repo(ws.get("repoUrl") or "")
        if org and workspace_id:
            org_map.setdefault(org[0].lower(), set()).add(workspace_id)
        dependents = ws.get("dependentRepos")
        if not workspace_id or not isinstance(dependents, list):
            continue
        for url in dependents:
            dependent = _extract_owner_repo(url) if isinstance(url, str) else None
            if dependent:
                dependent_org_map.setdefault(dependent[0].lower(), set()).add(workspace_id)
    return ws_map, org_map, dependent_org_map


def _refresh_workspace_map() -> Optional[tuple]:
    """Fetch the workstream list from the controller and return the fresh
    maps of :func:`_build_maps_from_workstreams`.

    Returns ``None`` when the controller could not be queried successfully —
    an unreachable controller or an HTTP/parse error surfaces from
    :func:`~controller_client._controller_get` as an ``{"ok": False, ...}``
    dict, which carries no ``"workstreams"`` list. This is distinct from a
    successful fetch that legitimately returns zero workstreams (a plain
    list, or a dict with an empty ``"workstreams"`` list). Callers must not
    treat the two the same: a fetch failure means "unknown state," not
    "no workspaces exist," and must not overwrite a previously-good cache
    with an empty one (see :func:`_get_cached_maps`).

    Archived workstreams are included (``includeArchived=true``). The map
    answers "which workspace owns this workstream," and an archived
    workstream still belongs to its workspace. Resolving ownership for
    archived rows is what lets the read tools (``workstream_context``,
    ``workstream_get_job``, ``workstream_get_status``) see an archived
    round at all; whether an *operation* is permitted on an archived
    workstream is a separate question answered by the write tools, which
    refuse it (see :func:`_archived_workstream_error`). The dispatch-capable
    map is built from a live-only fetch on purpose — dispatch is a property
    of a workstream that can still accept work.
    """
    import sys as _sys
    _cget = getattr(_sys.modules.get('server'), '_controller_get', None) or _controller_get
    result = _cget("/api/workstreams?includeArchived=true")
    if isinstance(result, list):
        entries = result
    elif isinstance(result, dict) and isinstance(result.get("workstreams"), list):
        entries = result["workstreams"]
    else:
        return None
    return _build_maps_from_workstreams(entries)


def _get_cached_maps(workstream_id: str = "", org: str = "") -> tuple:
    """Return ``(workstream_map, org_map, dependent_org_map)`` from the
    cache, refreshing if
    the cache is older than :data:`~config.WORKSPACE_CACHE_TTL` or if an
    expected key is missing.

    The lock is held only around cache reads and writes; the network fetch
    happens outside the lock so concurrent callers do not serialize behind a
    single slow I/O (double-checked-locking pattern).

    When the refresh fails (controller unreachable or error response), the
    previously-cached maps are returned unchanged instead of being clobbered
    by an empty result — a fetch failure must never look identical to "the
    controller confirmed there are no workspaces." If there is no prior
    cache at all (cold start with an immediate failure), empty maps are
    returned so callers get plain dicts rather than ``None``;
    :func:`_is_multi_workspace_mode` consults
    :func:`_has_ever_fetched_workspace_map` separately to fail closed in
    that cold-start case.
    """
    now = time.monotonic()
    with _workspace_map_lock:
        ws_map = _workspace_map_cache.get("map")
        org_map = _workspace_map_cache.get("org_map")
        dependent_org_map = _workspace_map_cache.get("dependent_org_map")
        fetched = _workspace_map_cache.get("fetched", 0.0)
        fresh = (ws_map is not None and org_map is not None
                 and dependent_org_map is not None
                 and (now - fetched) <= WORKSPACE_CACHE_TTL)
    needs_refresh = not fresh
    if fresh:
        if workstream_id and workstream_id not in ws_map:
            needs_refresh = True
        elif org and org not in org_map and org not in dependent_org_map:
            needs_refresh = True
    if not needs_refresh:
        return ws_map, org_map, dependent_org_map
    refreshed = _refresh_workspace_map()
    if refreshed is None:
        return (ws_map if ws_map is not None else {},
                org_map if org_map is not None else {},
                dependent_org_map if dependent_org_map is not None else {})
    new_ws_map, new_org_map, new_dependent_org_map = refreshed
    new_fetched = time.monotonic()
    with _workspace_map_lock:
        _workspace_map_cache["map"] = new_ws_map
        _workspace_map_cache["org_map"] = new_org_map
        _workspace_map_cache["dependent_org_map"] = new_dependent_org_map
        _workspace_map_cache["fetched"] = new_fetched
        _workspace_map_cache["fetch_ok_ever"] = True
    return new_ws_map, new_org_map, new_dependent_org_map


def _has_ever_fetched_workspace_map() -> bool:
    """Return ``True`` once ``/api/workstreams`` has been queried
    successfully at least once (even if it returned zero workstreams).

    Used by :func:`_is_multi_workspace_mode` to distinguish "we confirmed
    there are no workspace-bound workstreams" (an accurate empty state,
    safe to read as single-workspace/legacy mode) from "we have never
    successfully reached the controller" (an unknown state that must fail
    closed rather than default to the permissive legacy reading).
    """
    with _workspace_map_lock:
        return bool(_workspace_map_cache.get("fetch_ok_ever"))


def _workspace_for_workstream(workstream_id: str) -> Optional[str]:
    """Return the Slack workspace ID that owns *workstream_id*, or ``None``
    if the workstream is unknown or has no workspace assignment.
    """
    if not workstream_id:
        return None
    ws_map, _, _ = _get_cached_maps(workstream_id=workstream_id)
    return ws_map.get(workstream_id)


def _is_multi_workspace_mode() -> bool:
    """Return ``True`` when the controller is running in multi-workspace mode.

    Multi-workspace mode is detected when at least one registered workstream
    has a non-null ``slackWorkspaceId``.  Used by the temp-token validator to
    decide whether a workstream whose workspace cannot be resolved should be
    rejected (multi-workspace) or accepted as unscoped (legacy single-workspace).

    Fails closed: if the controller has never been queried successfully
    (unreachable since startup, or every attempt so far has errored), this
    returns ``True`` even though the cached map is empty, so that a
    temp-token request whose workstream cannot be resolved is rejected
    rather than silently treated as unscoped. Once a real fetch succeeds —
    even one that legitimately finds zero workspace-bound workstreams — the
    accurate empty-map reading (``False``, legacy single-workspace mode)
    takes over.
    """
    ws_map, _, _ = _get_cached_maps()
    if not _has_ever_fetched_workspace_map():
        return True
    return any(v for v in ws_map.values())


def _workspaces_for_org(org: str) -> set:
    """Return the set of Slack workspace IDs that declare at least one
    workstream on the given GitHub org.  Empty when no registered workstream
    ties that org to any workspace. The match ignores case, as GitHub does,
    so ``Example-Org`` and ``example-org`` name the same org.
    """
    if not org:
        return set()
    key = org.lower()
    _, org_map, _ = _get_cached_maps(org=key)
    return set(org_map.get(key, set()))


def _workspaces_naming_org(org: str) -> Optional[set]:
    """Return the set of workspace IDs that name the given GitHub org in any
    workstream, as its ``repoUrl`` or in its ``dependentRepos``, or ``None``
    when the workstream list has never been read.

    ``None`` is distinct from an empty set: an empty set means the controller
    confirmed that no workspace names the org, while ``None`` means the
    controller has been unreachable since startup and nothing is known, so a
    scope check built on this must fail closed. The match ignores case.
    """
    if not org:
        return set()
    key = org.lower()
    _, org_map, dependent_org_map = _get_cached_maps(org=key)
    if not _has_ever_fetched_workspace_map():
        return None
    return set(org_map.get(key, set())) | set(dependent_org_map.get(key, set()))


def _require_org_in_scope(org: str) -> None:
    """Raise :class:`PermissionError` if the current request's workspace
    scope does not permit operating on the given GitHub org.

    Unscoped callers always pass.  Scoped callers are accepted only when
    the org is unambiguously owned by a single workspace in their scope.
    An org that appears under multiple workspaces is denied for scoped
    callers because the controller's per-org PAT is last-wins; pass a
    ``workstream_id`` instead to disambiguate.
    """
    if not _get_workspace_scopes():
        return
    owners = _workspaces_for_org(org)
    if not owners:
        raise PermissionError(
            f"Token is not scoped to any workspace containing GitHub org '{org}'. "
            "Either pass a workstream_id that belongs to your scope, or ask "
            "the operator to link the org to a workspace via workstreams.yaml.")
    if len(owners) > 1:
        raise PermissionError(
            f"GitHub org '{org}' is registered under multiple Slack workspaces "
            f"({sorted(owners)}). Direct-org addressing is ambiguous for scoped "
            "tokens because the controller's per-org PAT is last-wins; pass a "
            "workstream_id instead so the workspace (and therefore the PAT) is "
            "uniquely determined.")
    (only_workspace,) = owners
    _require_workspace(only_workspace)


def _require_repo_in_scope(repo_url: str, branch: str = "") -> None:
    """Raise :class:`PermissionError` unless the current request's workspace
    scope covers the repository (and branch) a caller addressed directly.

    A tool that accepts an explicit ``repo_url`` reads memories, commits and
    narrative keyed by repository and branch, not by workstream, so the
    workstream-level checks never see it. This resolves the address to the
    workstreams that own it, archived ones included. When a workstream names
    *repo_url* on *branch*, that workstream must be in scope; otherwise some
    workstream naming the repository on any branch must be in scope. If no
    in-scope workstream names the repository, the caller is refused, so a
    scoped caller (a job token) cannot read another workspace's repository by
    naming it.

    The branch match is drawn from a repository-filtered listing, which
    excludes a workstream that names no repository. The repo-less fallback in
    :func:`_find_workstream_by_branch` (a branch-only workstream standing in
    for an unnamed repository) is deliberately *not* used here: it would let a
    scoped workspace that owns a repo-less workstream on *branch* authorize an
    unrelated repository that merely shares the branch name. Unscoped callers
    always pass.

    When the branch-owner listing cannot be read (the controller errors and
    :func:`_list_workstreams_on_branch` returns ``None``), the check fails
    closed: it refuses rather than falling through to the repository-wide
    check, which would otherwise authorize the branch whenever any in-scope
    workstream names the repository on another branch.

    Args:
        repo_url: The repository the caller named; empty passes.
        branch: The branch the caller named, or empty for the whole repository.

    Raises:
        PermissionError: When the caller is scoped and the address belongs to
            no workspace in its scope.
    """
    if not _get_workspace_scopes() or not repo_url:
        return
    if branch:
        owners = _list_workstreams_on_branch(repo_url, branch, enforce_scope=False)
        if owners is None:
            # The branch-owner listing could not be read (a controller error),
            # so whether another workspace owns this branch is unknown. Fail
            # closed rather than fall through to the repository-wide check,
            # which would authorize the branch whenever any in-scope
            # workstream names the repository on some other branch.
            raise PermissionError(
                f"Could not determine the owner of branch '{branch}' on repository "
                f"'{repo_url}' to verify workspace scope; refusing to authorize it.")
        if owners:
            # (repo_url, branch) is unique, so the first match is the owner.
            owner = owners[0]
            _require_workspace(owner.get("workspaceId") or owner.get("slackWorkspaceId"))
            return
    if _list_workstreams_on_branch(repo_url, "", enforce_scope=True):
        return
    raise PermissionError(
        f"Token is not scoped to any workspace with a workstream on repository '{repo_url}'. "
        "A job token reads only the repositories its own workspace's workstreams name.")


def _require_workstream_in_scope(workstream_id: str) -> None:
    """Resolve the workspace owning *workstream_id* and raise
    :class:`PermissionError` if the current request's token does not permit
    it.  No-op when the caller's token is unscoped.
    """
    if not _get_workspace_scopes():
        return
    ws_id = _workspace_for_workstream(workstream_id)
    _require_workspace(ws_id)


def _require_branch_in_scope(repo_url: str, branch: str) -> None:
    """Raise :class:`PermissionError` unless the current request's workspace
    scope covers the workstream a ``(repo_url, branch)`` address resolves to.

    For a caller that names its target by branch rather than by workstream
    id. The address is resolved without the scope filter, the way the
    controller resolves it (:func:`_find_workstream_by_branch`, including its
    fallback to a workstream that names no repository), so the workstream
    the controller would select is the one authorized, whichever workspace
    owns it. When no workstream resolves, the branch is new: the caller must
    name its repository, whose GitHub org must pass
    :func:`_require_org_in_scope` and whose repository and branch must pass
    :func:`_require_repo_in_scope`. The same repository checks apply when
    the branch resolves through the fallback to a workstream that names no
    repository while the caller passes ``repo_url``: the controller checks
    the job out in that repository, and owning a repo-less workstream on a
    branch name must not authorize an unrelated repository. A branch without
    a repository that resolves to nothing (no workstream, or several in
    different repositories) cannot be placed and is refused. Unscoped callers
    always pass.

    Args:
        repo_url: The repository the caller named, or empty.
        branch: The branch the caller named; empty is refused.

    Raises:
        PermissionError: When the caller is scoped and the address resolves
            to a workstream, or a repository, outside its scope, or cannot be
            resolved.
    """
    if not _get_workspace_scopes():
        return
    owner = _find_workstream_by_branch(repo_url, branch, enforce_scope=False)
    if owner:
        _require_workspace(owner.get("workspaceId") or owner.get("slackWorkspaceId"))
        if not repo_url or owner.get("repoUrl"):
            return
    owner_repo = _extract_owner_repo(repo_url) if repo_url else None
    if not branch or not owner_repo:
        raise PermissionError(
            f"Branch '{branch}' resolves to no workstream that names its repository, "
            "so a scoped token must also pass that repository as a GitHub repo_url "
            "(or pass a workstream_id).")
    _require_org_in_scope(owner_repo[0])
    _require_repo_in_scope(repo_url, branch)


# ---------------------------------------------------------------------------
# Dispatch-capable cache
# ---------------------------------------------------------------------------
# Short-lived cache of the per-workstream ``dispatchCapable`` flag.  The
# controller's workstream list emits ``"dispatchCapable": true`` only when
# set, so the cached map holds a small set of IDs rather than a full
# {id: bool} map.  TTL matches WORKSPACE_CACHE_TTL so both caches refresh
# on the same cadence — both come from the same /api/workstreams endpoint.

_dispatch_capable_cache: dict = {"ids": None, "fetched": 0.0}
_dispatch_capable_lock = threading.Lock()


def _fetch_workstream_entries() -> list:
    """Fetch the controller's workstream list for a capability check.

    Returns an empty list when the controller is unreachable or returns an
    unexpected payload. Every capability built on it therefore fails closed:
    an ar-manager that cannot reach its controller grants nothing.
    """
    try:
        import sys as _sys
        _cget = getattr(_sys.modules.get('server'), '_controller_get', None) or _controller_get
        result = _cget("/api/workstreams")
    except Exception:
        return []
    if isinstance(result, list):
        entries = result
    elif isinstance(result, dict):
        entries = result.get("workstreams", [])
    else:
        return []
    return entries if isinstance(entries, list) else []


def _refresh_dispatch_capable_ids() -> set:
    """Fetch the workstream list from the controller and return the set
    of workstream IDs that have ``dispatchCapable: true``.

    Returns an empty set when the controller is unreachable or returns a
    non-list payload.  The empty set is the fail-closed default: an
    ar-manager that cannot reach its controller refuses to grant dispatch.
    """
    ids = set()
    for ws in _fetch_workstream_entries():
        if not isinstance(ws, dict):
            continue
        if ws.get("dispatchCapable") is True:
            wid = ws.get("workstreamId")
            if wid:
                ids.add(wid)
    return ids


def _get_dispatch_capable_ids() -> set:
    """Return the cached set of dispatch-capable workstream IDs, refreshing
    if the cache is older than :data:`~config.WORKSPACE_CACHE_TTL`.
    """
    now = time.monotonic()
    with _dispatch_capable_lock:
        ids = _dispatch_capable_cache.get("ids")
        fetched = _dispatch_capable_cache.get("fetched", 0.0)
        fresh = (ids is not None
                 and (now - fetched) <= WORKSPACE_CACHE_TTL)
    if fresh:
        return ids
    new_ids = _refresh_dispatch_capable_ids()
    with _dispatch_capable_lock:
        _dispatch_capable_cache["ids"] = new_ids
        _dispatch_capable_cache["fetched"] = time.monotonic()
    return new_ids


def _require_dispatch_capable(
        tools: str = "workstream_register / workstream_update_config") -> None:
    """Raise :class:`PermissionError` when the calling workstream is not
    dispatch-capable.

    Args:
        tools: The tool or tools being called, named in the refusal.

    Unscoped tokens (superadmin) are always permitted.  Job-scoped HMAC
    tokens are denied when the calling workstream's ``dispatchCapable`` flag
    is ``false``.  Callers with neither identity (admin tokens without a
    workstream binding) are also permitted; the check targets the agent path.

    The fail-closed default means a workstream that just opted in may see up
    to :data:`~config.WORKSPACE_CACHE_TTL` seconds of denial before the cache
    refreshes — a deliberate trade for the guarantee that a broken controller
    cannot silently grant dispatch.
    """
    caller_ws_id = _get_token_workstream_id()
    if not caller_ws_id:
        return
    if caller_ws_id in _get_dispatch_capable_ids():
        return
    raise PermissionError(
        tools + " require the"
        " calling workstream to be dispatch-capable. The current"
        " workstream ('" + caller_ws_id + "') has dispatchCapable=false"
        " in the controller config. Operators enable this flag per"
        " workstream with workstream_update_config(...,"
        " dispatch_capable=True). Call workstream_introspect to see"
        " which grants are missing — the controller flag and the"
        " harness allowlist are separate, and a denial can come from"
        " either."
    )


# ---------------------------------------------------------------------------
# Tracker capabilities
# ---------------------------------------------------------------------------
# The controller's workstream list carries ``"trackerCapabilities": [...]``
# for a workstream granted any. There is one: ``planner``, whose agents may
# create tasks with every field set, edit any task in their workspace, and
# create releases. Cached on the same TTL as the dispatch flag, and failing
# closed the same way: a workstream whose grant cannot be read is not a
# planner.

TRACKER_PLANNER = "planner"

# Retired role names, read as the role that replaced them, so a workstream
# saved before the change keeps what it was granted.
_TRACKER_CAPABILITY_ALIASES = {"steward": TRACKER_PLANNER}

_tracker_capability_cache: dict = {"map": None, "fetched": 0.0}
_tracker_capability_lock = threading.Lock()


def _canonical_tracker_capability(capability: str) -> str:
    """Return the current name of a tracker role, mapping a retired name to
    the role that replaced it."""
    return _TRACKER_CAPABILITY_ALIASES.get(capability, capability)


def _refresh_tracker_capabilities() -> dict:
    """Return ``{workstream_id: set(capabilities)}`` from the controller."""
    caps = {}
    for ws in _fetch_workstream_entries():
        if not isinstance(ws, dict):
            continue
        granted = ws.get("trackerCapabilities")
        wid = ws.get("workstreamId")
        if wid and isinstance(granted, list):
            caps[wid] = {_canonical_tracker_capability(c)
                         for c in granted if isinstance(c, str)}
    return caps


def _get_tracker_capabilities(workstream_id: str) -> set:
    """Return the tracker capabilities granted to *workstream_id*, refreshing
    the cache when it is older than :data:`~config.WORKSPACE_CACHE_TTL`.
    """
    now = time.monotonic()
    with _tracker_capability_lock:
        caps = _tracker_capability_cache.get("map")
        fresh = (caps is not None
                 and (now - _tracker_capability_cache.get("fetched", 0.0))
                 <= WORKSPACE_CACHE_TTL)
    if not fresh:
        caps = _refresh_tracker_capabilities()
        with _tracker_capability_lock:
            _tracker_capability_cache["map"] = caps
            _tracker_capability_cache["fetched"] = time.monotonic()
    return caps.get(workstream_id, set())


def _is_tracker_planner(workstream_id: str) -> bool:
    """Return True when the agents of *workstream_id* hold the planner role."""
    return TRACKER_PLANNER in _get_tracker_capabilities(workstream_id)


# ---------------------------------------------------------------------------
# Tracker workspace scope
# ---------------------------------------------------------------------------
# A tracker project is owned by one workspace (its ``workspace_id``), and its
# releases and tasks belong to that workspace; the tracker reports the
# workspace on every project, release and task it returns. A caller limited
# to some workspaces sees and changes only what those workspaces own.


def _tracker_workspace_limit() -> Optional[str]:
    """Return the ``workspace_id`` query value that limits a tracker list to
    the caller's workspaces, or ``None`` when the caller is not limited.

    The tracker treats a present-but-empty value as "no workspace", so a
    limited caller can never widen its view by having no scopes listed.
    """
    scopes = _get_workspace_scopes()
    if not scopes:
        return None
    return ",".join(scopes)


def _require_tracker_record_in_scope(record: dict, kind: str) -> None:
    """Raise :class:`PermissionError` unless *record* — a tracker project,
    release or task — belongs to a workspace the caller may use.

    A record no workspace owns (a task with no project, or a project nobody
    has assigned) is out of every limited caller's scope. Unlimited callers
    always pass.
    """
    if not _get_workspace_scopes():
        return
    workspace_id = record.get("workspace_id") if isinstance(record, dict) else None
    if not _is_workspace_allowed(workspace_id):
        raise PermissionError(
            f"This {kind} belongs to a tracker project outside your workspace, or to"
            " no project a workspace owns, so it is not visible to you. A person"
            " assigns a project to a workspace with tracker_update_project(...,"
            " workspace_id=...).")


# ---------------------------------------------------------------------------
# Scope-filtered views over the workstream / task lists
# ---------------------------------------------------------------------------

def _filter_workstreams_by_scope(entries: list) -> list:
    """Return only those workstream-dict entries whose workspaceId is
    permitted by the current request's workspace scope.  Unscoped callers
    see everything; scoped callers see only in-scope workstreams.  Accepts
    the legacy ``slackWorkspaceId`` field for backward compatibility.
    """
    scopes = _get_workspace_scopes()
    if not scopes:
        return entries
    filtered = []
    for ws in entries:
        if isinstance(ws, dict):
            wsid = ws.get("workspaceId") or ws.get("slackWorkspaceId")
            if wsid in scopes:
                filtered.append(ws)
    return filtered


# ---------------------------------------------------------------------------
# Workstream lookup and capability helpers
# ---------------------------------------------------------------------------

def _pipeline_error(workstream_id: str, missing: str) -> dict:
    """Return a structured error for Tier 2 tools called on
    non-pipeline-capable workstreams.
    """
    return {
        "ok": False,
        "error": f"Workstream '{workstream_id}' does not support pipeline operations",
        "reason": f"Missing: {missing}",
        "suggestion": (
            "Use workstream_update_config to set the missing field, "
            "then use workstream_list to confirm pipeline_capable=true"
        ),
        "next_steps": [
            f"Call workstream_update_config with {missing}",
            "Then call workstream_list to confirm pipeline_capable=true",
        ],
    }


def _find_workstream(workstream_id: str) -> Optional[dict]:
    """Fetch a specific workstream from the controller's list.

    Archived workstreams are included (``includeArchived=true``) so an
    archived round still resolves — its dict carries ``archived=true``,
    which the write tools read to keep it read-only (see
    :func:`_archived_workstream_error`). Without this, addressing an
    archived workstream by id failed as "not found" for every read tool
    that resolves repo/branch through here.

    Enforces the current request's workspace scope as a side effect: a
    scoped caller looking up a workstream in an out-of-scope workspace
    receives ``None`` (the lookup appears to fail, rather than leaking
    existence or 403'ing from every call site independently).

    Returns:
        The workstream dict, or ``None`` if not found or not in scope.
    """
    import sys as _sys
    _cget = getattr(_sys.modules.get('server'), '_controller_get', None) or _controller_get
    result = _cget("/api/workstreams?includeArchived=true")
    if isinstance(result, list):
        for ws in result:
            if ws.get("workstreamId") == workstream_id:
                if _get_workspace_scopes() and not _is_workspace_allowed(
                        ws.get("workspaceId") or ws.get("slackWorkspaceId")):
                    return None
                return ws
    return None


def _find_workstream_by_branch(
        repo_url: str, branch: str, enforce_scope: bool = True) -> Optional[dict]:
    """Find a workstream by its default branch, optionally scoped to a
    repository.

    Archived workstreams are included, so a caller that addresses a branch
    (rather than an id) can still resolve an archived round — the shape a
    retrospective survey uses for a merged, archived QA round it found
    through ``workstream_list``. This is what lets :func:`workstream_context`
    return a job timeline for the repo+branch form, not only when a
    ``workstream_id`` was supplied, and what lets
    :func:`workstream_submit_task` refuse a branch-addressed submission to an
    archived round before the controller — which has no archived check — is
    contacted.

    Mirrors the controller's own branch resolution
    (``NotifierRegistry.resolveBranch``): with a ``repo_url`` the lookup is
    unambiguous and the single ``(branch, repo)`` match is returned — or,
    when no workstream on the branch names that repository, a workstream on
    the branch that names no repository at all, exactly as
    ``SlackNotifier.findWorkstreamByBranchAndRepo`` falls back; without
    one it falls back to branch-only matching and resolves **only** when
    exactly one workstream carries that default branch. An ambiguous
    branch-only match (two repositories sharing a branch) resolves to
    ``None`` here exactly as the controller refuses to route it — so the
    submit guard neither mis-attributes the ambiguity to archiving nor lets
    an archived round through on a branch the controller would reject anyway.

    Enforces workspace scope exactly as :func:`_find_workstream` does: a
    match owned by an out-of-scope workspace is skipped, so existence is
    not leaked to a scoped caller. The archived read-only guard is the one
    caller that passes ``enforce_scope=False``: an archived round is frozen
    for every caller regardless of workspace, and the scope filter would
    otherwise hide an out-of-scope archived round from the guard and let a
    write through (``memory_store`` applies no workspace scope of its own).

    Args:
        repo_url: The repository to scope the match to; empty for a
            branch-only lookup across every repository.
        branch: The ``defaultBranch`` to match. Required.
        enforce_scope: When True (the default) a match owned by an
            out-of-scope workspace is skipped. Pass False only for the
            archived-write guard, which must see an archived round even
            when the caller's scope would hide it.

    Returns:
        The workstream dict whose ``defaultBranch`` equals *branch* (the
        unique match when *repo_url* is empty), or ``None`` when there is no
        match or a branch-only lookup is ambiguous. When *enforce_scope* is
        True an out-of-scope match counts as no match.
    """
    if not branch:
        return None
    matches = _list_workstreams_on_branch(repo_url, branch, enforce_scope)
    if matches is None:
        return None
    if repo_url:
        if matches:
            # (branch, repo) is unique; the first match is the match.
            return matches[0]
        # The listing's repoUrl filter omits a workstream that names no
        # repository, but the controller's findWorkstreamByBranchAndRepo
        # falls back to such an unscoped round when no workstream names the
        # requested repository — so resolve it the same way here.
        unfiltered = _list_workstreams_on_branch("", branch, enforce_scope) or []
        for ws in unfiltered:
            if not ws.get("repoUrl"):
                return ws
        return None
    if len(matches) == 1:
        return matches[0]
    return None


def _list_workstreams_on_branch(
        repo_url: str, branch: str, enforce_scope: bool) -> Optional[list]:
    """List the workstreams (archived included) whose default branch is
    *branch* — every branch when *branch* is empty — filtered by the
    controller to *repo_url* when one is given.

    The repository filter is applied by the controller's listing, which
    matches on repository identity (SSH and HTTPS forms of one repository
    are the same repository), and it excludes a workstream that names no
    repository.

    Args:
        repo_url: The repository to filter to; empty for every repository.
        branch: The ``defaultBranch`` to match, or empty for every branch.
        enforce_scope: When True a workstream owned by an out-of-scope
            workspace is skipped.

    Returns:
        The matching workstream dicts in listing order, or ``None`` when the
        controller's response could not be read.
    """
    import sys as _sys
    _cget = getattr(_sys.modules.get('server'), '_controller_get', None) or _controller_get
    from urllib.parse import urlencode
    params = {"includeArchived": "true"}
    if repo_url:
        params["repoUrl"] = repo_url
    result = _cget("/api/workstreams?" + urlencode(params))
    if isinstance(result, list):
        entries = result
    elif isinstance(result, dict) and isinstance(result.get("workstreams"), list):
        entries = result["workstreams"]
    else:
        return None
    matches = []
    for ws in entries:
        if not isinstance(ws, dict) or (branch and ws.get("defaultBranch") != branch):
            continue
        if enforce_scope and _get_workspace_scopes() and not _is_workspace_allowed(
                ws.get("workspaceId") or ws.get("slackWorkspaceId")):
            continue
        matches.append(ws)
    return matches


def _archived_workstream_error(
        operation: str, workstream_id: str,
        ws: Optional[dict] = None) -> Optional[dict]:
    """Return an error dict when *workstream_id* names an archived
    workstream, or ``None`` when it is live, unknown, or out of scope.

    Archived workstreams are read-only: their context, memories and job
    history stay queryable, but no job may be submitted to them and their
    configuration may not be changed. The write tools call this before they
    contact the controller so the refusal names archiving as the reason
    rather than surfacing as a generic controller error. Resolving an
    archived workstream's ownership now succeeds (see
    :func:`_find_workstream`), so this explicit guard — not the former
    accidental scope-resolution failure — is what keeps writes off an
    archived workstream.

    An unknown or out-of-scope workstream resolves to ``None`` here so the
    caller's existing not-found / scope handling still runs; this guard
    speaks only to the archived case. It protects a workstream addressed by
    id, so every caller resolves its target to an id before calling: the
    submit tool resolves a ``target_branch`` through
    :func:`_find_workstream_by_branch`, and ``memory_store`` resolves both an
    explicit ``repo_url`` + ``branch`` and the token-bound workstream, rather
    than leaving any of those forms to the controller's own archived handling.

    A caller that has already resolved the workstream dict (possibly through
    a scope-independent lookup) passes it as *ws* so this guard reads its
    ``archived`` flag directly instead of re-fetching through the
    scope-filtered :func:`_find_workstream`, which would re-hide an
    out-of-scope archived round the caller deliberately resolved.

    Args:
        operation: What the caller was attempting, phrased to complete
            "Cannot <operation>:" — e.g. ``"submit a task"``.
        workstream_id: The workstream the write was aimed at.
        ws: An already-resolved workstream dict for *workstream_id*. When
            given it is used directly; when ``None`` the workstream is
            fetched via the scope-filtered :func:`_find_workstream`.

    Returns:
        An ``{"ok": False, ...}`` dict naming archiving as the reason, or
        ``None`` when the workstream is not archived (or not resolvable).
    """
    if not workstream_id:
        return None
    if ws is None:
        import sys as _sys
        _find = getattr(_sys.modules.get('server'), '_find_workstream', None) or _find_workstream
        ws = _find(workstream_id)
    if not ws or not ws.get("archived"):
        return None
    return {
        "ok": False,
        "error": (
            f"Cannot {operation}: workstream '{workstream_id}' is archived. "
            "Archived workstreams are read-only — their context, memories and "
            "job history remain readable, but no new job may be submitted to "
            "them and their configuration may not be changed."
        ),
        "next_steps": [
            f"Unarchive it first with workstream_unarchive('{workstream_id}') to resume work",
            "Or target a live workstream — workstream_list marks which are archived",
        ],
    }


def _archived_branch_error(
        operation: str, repo_url: str, branch: str) -> Optional[dict]:
    """Return an error dict when the round whose default branch is *branch*
    in *repo_url* is archived, or ``None`` when it is live or unregistered.

    The write tools that accept an explicit branch alongside a workstream
    (``memory_store``, ``project_verify_branch``, ``project_commit_plan``,
    ``github_create_pr``) act on that branch, not on the workstream record
    they resolved it through. A live workstream id combined with an archived
    round's branch would pass a guard keyed on the id while the write lands on
    the archived round, so these tools guard the branch they actually write
    to through here.

    The lookup uses ``enforce_scope=False`` and hands its dict to
    :func:`_archived_workstream_error` directly: an archived round is frozen
    for every caller regardless of workspace, and a scope-filtered lookup
    would hide an out-of-scope archived round and let the write through.

    Args:
        operation: What the caller was attempting, phrased to complete
            "Cannot <operation>:" — e.g. ``"store a memory"``.
        repo_url: The repository the branch belongs to; empty for a
            branch-only lookup (which resolves only an unambiguous match).
        branch: The branch the write targets.

    Returns:
        An ``{"ok": False, ...}`` dict naming archiving as the reason, or
        ``None`` when no archived round has *branch* as its default branch.
    """
    import sys as _sys
    _by_branch = (getattr(_sys.modules.get('server'), '_find_workstream_by_branch', None)
                  or _find_workstream_by_branch)
    ws = _by_branch(repo_url, branch, enforce_scope=False)
    target = (ws.get("workstreamId", "") or "") if ws else ""
    return _archived_workstream_error(operation, target, ws=ws)


def _archived_round_error(operation: str, workstream_id: str,
                          branch: str) -> Optional[dict]:
    """Return an error dict when a pull-request write would land on an
    archived round, or ``None`` when it would not.

    The pull-request write tools (``github_update_pr``,
    ``github_set_pr_state``, ``github_pr_comment``) resolve their target
    through a workstream (``workstream_id``, else the one bound to the
    request's token) and optionally an explicit ``branch``. Both are guarded:
    the workstream by :func:`_archived_workstream_error`, and a branch other
    than that workstream's own default branch by
    :func:`_archived_branch_error`, so a live workstream cannot reach another
    round's archived branch through it. Direct ``org``/``repo`` addressing
    carries no workstream and is not passed here.

    Args:
        operation: What the caller was attempting, phrased to complete
            "Cannot <operation>:" — e.g. ``"comment on a pull request"``.
        workstream_id: The workstream the caller named; empty for the one
            bound to the request's token.
        branch: The explicit branch the caller named; empty for none.

    Returns:
        An ``{"ok": False, ...}`` dict naming archiving as the reason, or
        ``None``.
    """
    import sys as _sys
    srv = _sys.modules.get('server')
    token_ws = getattr(srv, '_get_token_workstream_id', None) or _get_token_workstream_id
    find = getattr(srv, '_find_workstream', None) or _find_workstream
    effective_ws = workstream_id or token_ws() or ""
    ws = find(effective_ws) if effective_ws else None
    archived_err = _archived_workstream_error(operation, effective_ws, ws=ws)
    if archived_err or not branch or branch == (ws or {}).get("defaultBranch"):
        return archived_err
    return _archived_branch_error(operation, (ws or {}).get("repoUrl", ""), branch)
