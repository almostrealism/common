"""Workstreams whose jobs commit to the same repository branch.

A FlowTree job checks out every repository of its workstream on the same
branch: the workstream's own ``repoUrl`` and each of its ``dependentRepos``.
So a workstream whose primary repository is elsewhere, but which lists a
repository among its dependents, commits to that repository's branch exactly as
a workstream tracking the repository does. Two such workstreams on one branch
mean two agents on it.

The submit-time collision guard in ``workstream_submit_tools`` reads the
in-flight jobs of every workstream this module names, so a submission is
refused while any workstream committing to the same repository branch has work
in flight, not only the workstream the submission resolved to.
"""

import server
import workspace_map


def _repository_keys(urls) -> set:
    """The lowercased ``(owner, repo)`` pairs of the parseable ``urls``.

    Repository identity is compared on the parsed owner and name, so the SSH
    and HTTPS spellings of one GitHub repository are the same repository.
    """
    keys = set()
    for url in urls:
        parsed = server._extract_owner_repo(url) if url else None
        if parsed:
            keys.add(tuple(part.lower() for part in parsed))
    return keys


def _workstream_repositories(ws: dict) -> list:
    """The repositories a job on ``ws`` checks out: its own and its dependents."""
    repos = [ws.get("repoUrl") or ""]
    dependents = ws.get("dependentRepos")
    if isinstance(dependents, list):
        repos.extend(d for d in dependents if isinstance(d, str))
    return repos


def committing_workstream_ids(resolved_ws_id: str, resolved_ws, repo_url: str,
                              branch: str) -> list:
    """List the other live workstreams whose jobs commit to the job's branch.

    The job's repositories are the submission's ``repo_url`` (the controller
    makes it the job's primary checkout), the resolved workstream's
    ``repoUrl`` and its ``dependentRepos``. Every live workstream on the same
    branch whose own repositories share one of them is named, except the
    resolved workstream itself and a workstream whose branch is its own base
    branch (a trunk, which many workstreams merge into but none owns).

    Nothing is read for a submission that resolved to no workstream: the
    guard reads no controller state for an unregistered branch, and the
    controller's own submit path (``CompanionDispatch``) resolves such a
    branch to the workstream that carries it as a dependent repository and
    applies the same in-flight rule to it and to every other workstream
    committing to the branch.

    Only workstreams inside the caller's scope are named: the listing skips
    out-of-scope workspaces and ``_require_workstream_in_scope`` is applied to
    each match. A listing the controller could not answer contributes nothing,
    as every other read of the guard does.

    Args:
        resolved_ws_id: The resolved workstream id, or ``""`` (nothing is read).
        resolved_ws: The resolved workstream dict, or ``None`` (nothing is read).
        repo_url: The submission's ``repo_url``, or ``""``.
        branch: The submission's ``target_branch``, or ``""`` for the
            resolved workstream's ``defaultBranch``.

    Returns:
        The ids of the other workstreams, in listing order, each once.
    """
    if not resolved_ws_id or not resolved_ws:
        return []
    branch = branch or resolved_ws.get("defaultBranch") or ""
    if not branch:
        return []
    job_repos = _repository_keys([repo_url] + _workstream_repositories(resolved_ws))
    if not job_repos:
        return []
    listing = workspace_map._list_workstreams_on_branch("", branch, enforce_scope=True)
    ids = []
    for ws in listing or []:
        ws_id = ws.get("workstreamId") or ""
        if (not ws_id or ws_id == resolved_ws_id or ws_id in ids or ws.get("archived")
                or branch == (ws.get("baseBranch") or "master")):
            continue
        if not job_repos & _repository_keys(_workstream_repositories(ws)):
            continue
        try:
            server._require_workstream_in_scope(ws_id)
        except PermissionError:
            continue
        ids.append(ws_id)
    return ids
