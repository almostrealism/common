"""Companion pull requests in a workstream's dependent repositories.

A workstream with dependent repositories works one branch name in several
repositories at once, so the branch may have an open pull request in each of
them: the primary repository's and a companion in every dependent one. The PR
tools (``github_pr_find``, ``github_pr_review_comments``, ``github_pr_reviews``,
``github_pr_conversation``) resolve the primary repository by default. Left at
that, an agent asked to resolve review feedback sees the primary PR alone and
reports "nothing to do" while a companion PR has open threads. The helpers here
extend a tool's answer to every repository's open PR for the branch, each
labelled by repository, whenever the caller did not address one repository
explicitly with ``org``/``repo``.

The module is reached through ``server`` for every GitHub call, so the test
suite's patches on ``server._github_request`` and friends apply unchanged. It
is not a ``*_tools`` module: it registers no tools of its own.
"""

import logging
from typing import Callable, Optional

import github_api
import workspace_map

_log = logging.getLogger(__name__)


def companion_repos(workstream_id: str, org: str, repo: str) -> list:
    """List the dependent repositories whose PRs a tool call should cover.

    Args:
        workstream_id: The workstream named by the caller, or empty to use the
            one bound to the request's token.
        org: The caller's explicit org. Any explicit address means the caller
            asked about one repository, so no companions are added.
        repo: The caller's explicit repository name.

    Returns:
        ``(owner, repo)`` tuples for each dependent repository of the
        workstream that is on GitHub, in configuration order; empty when the
        call is explicitly addressed, no workstream resolves, or it has no
        dependent repositories. For a workspace-scoped caller, a dependent
        repository is left out (and logged) when its org is named by a
        workspace other than the workstream's own, or when that cannot be
        determined (see
        :func:`_dependent_org_in_scope`). A repository listed twice, in any
        letter case, is covered once, under its first spelling, since GitHub
        matches owner and repository names without regard to case.
    """
    return dependent_repos(workstream_id, org, repo)[0]


def dependent_repos(workstream_id: str, org: str, repo: str) -> tuple:
    """Split the workstream's dependent repositories into those a tool call
    may read and those it must leave out.

    :func:`companion_repos` keeps only the first list, which suits a listing
    tool. A caller that must fail closed (a merge-readiness verdict) reads the
    rest too: a repository left out was configured but never inspected, and a
    workstream whose configuration could not be read may have companions
    nobody looked for; neither is the same as having no companion.

    Args:
        workstream_id: The workstream named by the caller, or empty to use the
            one bound to the request's token.
        org: The caller's explicit org; any explicit address means no
            companions.
        repo: The caller's explicit repository name.

    Returns:
        ``(readable, unconfirmed, error)``: two lists of ``(owner, repo)``
        tuples in configuration order, and an error. ``unconfirmed`` holds the
        dependent repositories left out because
        :func:`_dependent_org_in_scope` could not confirm their org for a
        workspace-scoped caller. ``error`` is ``None``, or a reason when a
        workstream resolved but its configuration could not be read (the
        controller failed, the workstream is missing or out of scope, or its
        ``dependentRepos`` is not a list of strings): its dependent
        repositories are then unknown, not absent. An entry that is not a
        GitHub repository URL is an error as well, reported alongside the
        entries that did parse, since the dependency it names was never
        inspected. A missing or ``null`` ``dependentRepos`` means no
        dependents.
    """
    if org or repo:
        return [], [], None
    effective = workstream_id or server._get_token_workstream_id() or ""
    if not effective:
        return [], [], None
    ws = server._find_workstream(effective)
    if not isinstance(ws, dict):
        return [], [], (f"workstream {effective} could not be read, so its "
                        "dependent repositories are unknown")
    configured = ws.get("dependentRepos")
    if configured is None:
        configured = []
    if not isinstance(configured, list) or not all(isinstance(u, str) for u in configured):
        return [], [], (f"workstream {effective} lists its dependent repositories "
                        "in an unreadable form, so they are unknown")
    repos = []
    unconfirmed = []
    unparsed = 0
    seen = set()
    for url in configured:
        parsed = github_api._extract_owner_repo(url)
        if not parsed:
            unparsed += 1
            continue
        key = (parsed[0].lower(), parsed[1].lower())
        if key in seen:
            continue
        seen.add(key)
        if not _dependent_org_in_scope(effective, parsed[0]):
            _log.warning("Skipping dependent repository %s/%s of workstream %s: its org "
                         "is not confirmed as named by the workstream's own "
                         "workspace alone", parsed[0], parsed[1], effective)
            unconfirmed.append(parsed)
            continue
        repos.append(parsed)
    if unparsed:
        return repos, unconfirmed, (
            f"workstream {effective} lists {unparsed} dependent repository "
            "entr(ies) that are not GitHub repository URLs, so those "
            "dependencies are unknown")
    return repos, unconfirmed, None


def _dependent_org_in_scope(workstream_id: str, owner: str) -> bool:
    """Return whether a scoped caller may read a dependent repository's org.

    The proxy routes each request through the PAT configured for the org it
    is addressed to, so reading a dependent repository in an org another
    workspace names would use that workspace's token. Unscoped callers may
    read any org. A scoped caller may read the org only when the workspace map
    shows it named by exactly one workspace, the one that owns the
    workstream. An org counts as named whether a workstream lists it as its
    ``repoUrl`` or among its ``dependentRepos``, so a current map always
    shows the workstream's own workspace naming the dependent's org.

    Every other reading fails closed: the workstream's workspace does not
    resolve, the workstream list has never been read, or the map shows no
    workspace naming the org, which happens only when the map is stale
    because a refresh failed after the dependency was added.

    Args:
        workstream_id: The workstream whose dependent repository this is.
        owner: The dependent repository's org.

    Returns:
        ``True`` when the dependent repository may be read.
    """
    if not server._get_workspace_scopes():
        return True
    own = server._workspace_for_workstream(workstream_id)
    if not own:
        return False
    owners = workspace_map._workspaces_naming_org(owner)
    return owners == {own}


def find_prs(repos: list, branch: str, state: str = "open") -> list:
    """Look up the pull request for ``branch`` in each of ``repos``.

    The GitHub org used to route the proxy's token is switched to each
    repository's owner for its lookup and restored afterwards, so the
    caller's own subsequent requests still go to the primary repository's
    org.

    Args:
        repos: ``(owner, repo)`` tuples to search.
        branch: The branch name shared by every repository.
        state: The PR state to search for, as in ``_find_pr_by_branch``.

    Returns:
        One entry per repository: ``repo`` (``owner/name``), ``found``, and
        for a found PR its ``number``, ``url``, ``title`` and ``state``; an
        ``error`` instead when the lookup failed.
    """
    entries = []
    for owner, name in repos:
        entry = {"repo": f"{owner}/{name}", "found": False}
        if not branch:
            entry["error"] = "no branch available to locate the companion PR"
            entries.append(entry)
            continue
        lookup = in_org(owner, lambda o=owner, n=name: server._find_pr_by_branch(
            o, n, branch, state=state))
        if not lookup.get("ok"):
            entry["error"] = lookup.get("error", "PR lookup failed")
        elif lookup.get("found"):
            pr = lookup["pr"]
            entry.update({
                "found": True,
                "number": pr.get("number"),
                "url": pr.get("html_url"),
                "title": pr.get("title"),
                "state": pr.get("state"),
            })
        entries.append(entry)
    return entries


def resolve_primary_pr(owner: str, repo: str, branch: str,
                       pr_number: int) -> tuple:
    """Return the primary repository's PR number, looking it up by branch
    when the caller passed none.

    Args:
        owner: The primary repository's owner.
        repo: The primary repository's name.
        branch: The branch to look the open PR up by.
        pr_number: The caller's PR number, or ``0`` to look one up.

    Returns:
        ``(number, None)`` — ``number`` is ``0`` when the branch has no open
        PR in the primary repository — or ``(0, error_dict)`` when the
        lookup could not be made.
    """
    if pr_number:
        return pr_number, None
    if not branch:
        return 0, {"ok": False,
                   "error": "pr_number is required when no branch resolves"}
    lookup = server._find_open_pr_by_branch(owner, repo, branch)
    if not lookup.get("ok"):
        return 0, lookup
    if not lookup.get("found"):
        return 0, None
    return lookup["pr"].get("number") or 0, None


PAGE_FIELDS = ("total", "offset", "limit", "next_offset", "complete", "truncated",
               "omitted", "omitted_before", "omitted_after", "thread_count", "author",
               "changed_threads", "listing_version", "listing_complete",
               "listing_changed")
"""Fields a listing reports about which part of its PR's items it returned;
:func:`combine` keeps them on that repository's ``prs`` entry."""


def combine(key: str, owner: str, repo: str, pr_number: int, branch: str,
            companions: list, fetch: Callable[[str, str, int], dict],
            primary_error: Optional[dict] = None) -> dict:
    """Fetch one PR listing (``comments`` or ``reviews``) for the primary PR
    and every companion PR and merge them into one labelled answer.

    Without companions the primary listing is returned exactly as ``fetch``
    produced it, so single-repository workstreams see no change. With
    companions every item carries ``repo`` and ``pr_number``, ``count`` is the
    total across repositories, and ``prs`` summarizes each repository's PR and
    its own count — a "0" for the primary PR can never hide a companion's
    open items.

    Args:
        key: The list field of ``fetch``'s result to merge.
        owner: The primary repository's owner.
        repo: The primary repository's name.
        pr_number: The primary PR's number, or ``0`` when it has none.
        branch: The branch shared by every repository.
        companions: ``(owner, repo)`` tuples from :func:`companion_repos`.
        fetch: Reads one PR's listing: ``fetch(owner, repo, number)``
            returning ``{"ok": True, key: [...]}`` or an error dict.
        primary_error: The error dict of a failed primary PR lookup, or
            ``None``. When set, the primary PR is not fetched; the error is
            reported on the primary entry and the companions are still read.

    Returns:
        The merged result. Without companions, a failed primary listing is
        returned as its error dict; with companions it is reported as the
        primary entry's ``error`` in ``prs`` and the companions are still
        read, so one failed request cannot hide the others' items. An
        ``agent_login`` reported by a listing (review comments) is kept on
        that repository's entry in ``prs``. Each repository is read through
        the token configured for its own org, so the logins can differ: the
        merged result carries ``agent_login`` only when every listing that
        reported one reported the same login. A listing's paging fields
        (:data:`PAGE_FIELDS`) are kept on its ``prs`` entry, and the merged
        result's ``truncated`` is ``True`` when any listing's is, so a page
        cut in one repository is never hidden by the merge; its
        ``listing_complete``, when the listings report one, is ``True`` only
        when every repository with a PR (or a failed read) reports it.
    """
    if primary_error:
        primary: dict = primary_error
    else:
        primary = fetch(owner, repo, pr_number) if pr_number else {"ok": True, key: []}
    if not companions:
        if primary_error:
            return primary_error
        if not pr_number:
            return {"ok": True, key: [], "count": 0, "found": False,
                    "note": f"No open PR found for branch '{branch}'"}
        return primary

    primary_entry = {"repo": f"{owner}/{repo}", "found": bool(pr_number)}
    if pr_number:
        primary_entry["number"] = pr_number
    entries = [(primary_entry, primary)]
    for entry in find_prs(companions, branch):
        if not entry.get("found"):
            entries.append((entry, None))
            continue
        c_owner, c_name = entry["repo"].split("/", 1)
        result = in_org(c_owner, lambda o=c_owner, n=c_name, num=entry["number"]:
                         fetch(o, n, num))
        entries.append((entry, result))

    items = []
    prs = []
    agent_logins = set()
    for entry, result in entries:
        summary = dict(entry)
        if result is None:
            if "error" not in summary:
                summary["count"] = 0
        elif not result.get("ok", True):
            summary["error"] = result.get("error", "request failed")
        else:
            listed = result.get(key) or []
            summary["count"] = len(listed)
            summary.update({k: result[k] for k in PAGE_FIELDS if k in result})
            if result.get("agent_login"):
                summary["agent_login"] = result["agent_login"]
                agent_logins.add(result["agent_login"])
            for item in listed:
                items.append(dict(item, repo=entry["repo"], pr_number=entry.get("number")))
        prs.append(summary)
    merged = {"agent_login": next(iter(agent_logins))} if len(agent_logins) == 1 else {}
    if any("truncated" in p for p in prs):
        merged["truncated"] = any(p.get("truncated") for p in prs)
    if any("listing_complete" in p for p in prs):
        merged["listing_complete"] = all(p.get("listing_complete") for p in prs
                                         if p.get("found") or "error" in p)
    return {
        **merged,
        "ok": True,
        key: items,
        "count": len(items),
        "prs": prs,
        "note": ("This branch has a pull request in more than one repository; "
                 "every item is labelled with its repo and pr_number. Review "
                 "feedback on any of these PRs is in scope. Reply with "
                 "github_pr_reply using that item's org/repo and pr_number."),
    }


def in_org(owner: str, call: Callable[[], dict]) -> dict:
    """Run ``call`` with the proxy's GitHub org set to ``owner``, restoring
    the previous org afterwards."""
    token = github_api._current_github_org.set(owner)
    try:
        return call()
    finally:
        github_api._current_github_org.reset(token)


# Bound last: the helpers above need ``server`` only when called, and
# ``server`` may import this module while it loads (see ``pr_lookup``).
import server  # noqa: E402
