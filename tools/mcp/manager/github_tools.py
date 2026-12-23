"""
GitHub tools for the AR Manager MCP server.

Split out of ``server.py`` for length. The tools are unchanged; only their
address is. See ``tracker_tools`` for the two conventions this module also
follows — the ``_tools`` suffix that makes it visible to tool discovery, and
reaching helpers through ``server`` so the suite's patches still apply.

The private helpers these tools use stay in ``server.py`` deliberately. Several
are patched by name in the tests, and moving them would relocate a seam without
moving the code that depends on it.
"""

import base64
import binascii
import re
from typing import Optional
from urllib.parse import quote

import github_api
import github_check_status
import merge_readiness
import companion_prs
import private_link_incident
import review_threads
import server
from server import mcp

# GitHub renders a light/dark badge image via a <picture> element with
# <source> variants in Copilot's PR overview review bodies. It carries no
# information for an agent reading the body, only markup noise. The badge's
# shape is exactly two prefers-color-scheme <source> variants plus a
# fallback <img>, nothing else — a <picture> wrapping anything more (a
# reviewer's screenshot, descriptive text, extra images) is real content and
# must survive verbatim.
_PICTURE_RE = re.compile(r"<picture>(.*?)</picture>", re.DOTALL | re.IGNORECASE)
_SOURCE_DARK_RE = re.compile(
    r"<source\b[^>]*media=[\"']\(prefers-color-scheme:\s*dark\)[\"'][^>]*/?>",
    re.IGNORECASE)
_SOURCE_LIGHT_RE = re.compile(
    r"<source\b[^>]*media=[\"']\(prefers-color-scheme:\s*light\)[\"'][^>]*/?>",
    re.IGNORECASE)
_IMG_RE = re.compile(r"<img\b[^>]*/?>", re.IGNORECASE)
_ANY_TAG_RE = re.compile(r"<[^>]+>")


def _is_picture_badge(inner: str) -> bool:
    """True when a <picture> element's content is exactly the light/dark
    badge shape GitHub embeds: a dark and a light source variant plus a
    single fallback img, with no other tags or text.
    """
    if not _SOURCE_DARK_RE.search(inner) or not _SOURCE_LIGHT_RE.search(inner):
        return False
    if _ANY_TAG_RE.sub("", inner).strip():
        return False
    return (len(_ANY_TAG_RE.findall(inner)) == 3
            and len(_IMG_RE.findall(inner)) == 1)


def _strip_picture_badges(body: str) -> str:
    """Remove ``<picture>...</picture>`` badge markup from a review body.

    Only the specific light/dark badge shape is removed (see
    ``_is_picture_badge``); a ``<picture>`` block carrying a screenshot or
    other meaningful content is left untouched.
    """
    if not isinstance(body, str):
        return body
    return _PICTURE_RE.sub(
        lambda m: "" if _is_picture_badge(m.group(1)) else m.group(0), body)


def _resolve_pr_listing(tool: str, pr_number: int, workstream_id: str,
                        branch: str, org: str, repo: str) -> tuple:
    """Resolve the repositories and primary PR a PR-listing tool reads.

    Shared by ``github_pr_review_comments``, ``github_pr_reviews`` and
    ``github_pr_conversation``: checks scope, resolves the primary repository,
    looks the primary PR up by branch when ``pr_number`` is ``0``, and lists the
    dependent repositories whose companion PRs the answer must also cover.

    Args:
        tool: The calling tool's name, for the audit line.
        pr_number: The caller's PR number, or ``0`` to look it up by branch.
        workstream_id: Workstream to resolve the repository from.
        branch: Branch hint.
        org: Explicit GitHub org, paired with ``repo``.
        repo: Explicit repository name, paired with ``org``.

    Returns:
        ``(owner, repo, pr_number, branch, companions, primary_error, None)``
        on success or ``(None, None, 0, None, None, None, error_dict)``. When
        the primary PR lookup fails on a workstream with companions, that is
        not an overall failure: ``pr_number`` is ``0`` and ``primary_error``
        carries the lookup's error dict so the companions are still read, as
        :func:`github_pr_find` does. Without companions the lookup failure is
        the overall error.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    owner, repo_name, effective_branch, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo)
    if err:
        return None, None, 0, None, None, None, err
    companions = companion_prs.companion_repos(workstream_id, org, repo)
    number, primary_error = companion_prs.resolve_primary_pr(
        owner, repo_name, effective_branch, pr_number)
    if primary_error and not companions:
        return None, None, 0, None, None, None, primary_error
    server._audit(tool, pr_number=number)
    return owner, repo_name, number, effective_branch, companions, primary_error, None


@mcp.tool()
def github_pr_find(
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
    state: str = "open",
) -> dict:
    """Find a pull request for a branch.

    Defaults to open pull requests. Asking whether a branch's work has
    already landed needs ``state="merged"`` or ``state="all"`` — a merged
    pull request is invisible to the default, which is why a finished
    workstream can look as though it never had one.

    When called without ``org``/``repo`` on a workstream with dependent
    repositories, the top-level fields still describe the primary
    repository's PR, and ``prs`` lists the branch's PR in every repository —
    the primary one and each dependent repository's companion PR — each
    labelled by ``repo``.

    Args:
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch to search for. Defaults to workstream's defaultBranch.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. When set, bypasses workstream resolution — useful
            when no workstream exists for the repo. Scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.
        state: Which pull requests to consider — ``open`` (default),
            ``closed``, ``merged``, or ``all``. ``closed`` follows GitHub and
            includes merged ones; ``merged`` narrows to those actually merged
            rather than abandoned. ``all`` returns the most recently updated
            regardless of state.

    Returns:
        PR details if found, or error. The returned ``state`` is GitHub's own
        value, so a merged pull request reports ``closed``; ``merged`` and
        ``merged_at`` distinguish it. When the primary lookup fails on a
        workstream with dependent repositories, the companions are still
        searched: the answer is ``found=False`` with the failure in ``error``
        and on the primary entry of ``prs``. An invalid ``state`` is always
        returned as the lookup's own ``ok=False`` error.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    repo_arg = repo
    owner, repo, effective_branch, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo)
    if err:
        return err

    server._audit("github_pr_find", workstream_id=workstream_id,
           branch=effective_branch, state=state)

    lookup = server._find_pr_by_branch(owner, repo, effective_branch, state=state)
    companions = companion_prs.companion_repos(workstream_id, org, repo_arg)
    if not lookup.get("ok"):
        # An invalid state is the caller's error, not a lookup failure; report it as such.
        if not companions or state not in server.PR_STATES:
            return lookup
        result = {"ok": True, "found": False, "branch": effective_branch,
                  "searched_state": state,
                  "error": lookup.get("error", "PR lookup failed")}
    elif not lookup.get("found"):
        result = {"ok": True, "found": False, "branch": effective_branch,
                  "searched_state": state}
    else:
        pr = lookup["pr"]
        result = {
            "ok": True,
            "found": True,
            "number": pr.get("number"),
            "title": pr.get("title"),
            "url": pr.get("html_url"),
            "state": pr.get("state"),
            # Merged is not a GitHub state, so surface it explicitly rather than
            # making every caller re-derive it from merged_at.
            "merged": bool(pr.get("merged_at")),
            "merged_at": pr.get("merged_at"),
            "branch": effective_branch,
            "searched_state": state,
        }

    if companions:
        primary = {"repo": f"{owner}/{repo}", "found": result["found"]}
        if result["found"]:
            primary.update({k: result[k] for k in ("number", "url", "title", "state")})
        if "error" in result:
            primary["error"] = result["error"]
        result["repo"] = f"{owner}/{repo}"
        result["prs"] = [primary] + companion_prs.find_prs(
            companions, effective_branch, state)
        result["note"] = ("This workstream has dependent repositories; prs lists "
                          "the branch's pull request in every repository. Review "
                          "feedback on any of them is in scope.")
    return result

@mcp.tool()
def github_pr_review_comments(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
    include_resolved: bool = False,
    full_history: bool = False,
    offset: int = 0,
    limit: int = 0,
) -> dict:
    """Get code review comments on a pull request.

    Only comments attached to a review thread are covered here — the
    overview text a reviewer (including GitHub Copilot) writes as the body
    of the review itself is a separate surface; use ``github_pr_reviews``
    for that. Issue-style conversation comments are a third surface, read
    by ``github_pr_conversation``.

    When called without ``org``/``repo`` on a workstream with dependent
    repositories, the answer covers the branch's open PR in every repository
    — the primary one and each dependent repository's companion PR — and
    labels every item with its ``repo`` and ``pr_number``; ``count`` is the
    total and ``prs`` gives each repository's PR and its own count.

    Args:
        pr_number: The PR number in the primary repository. ``0`` (the
            default) looks up the branch's open PR there.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint (used for repo resolution and PR lookup).
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.
        include_resolved: When True, comments from resolved threads are
            included too, each carrying an ``is_resolved`` field. Defaults
            to False, which returns only unresolved-thread comments with no
            ``is_resolved`` field, matching prior behaviour. A thread that
            has been resolved (e.g. after a fix) disappears from the default
            view even though the original finding is still on record —
            pass ``include_resolved=True`` to see it.
        full_history: When True, return every comment of every thread, in a
            stable order — thread by thread, the thread with the oldest root
            first, each thread's comments in order — one page at a time
            (``offset``/``limit``). Defaults to False: the newest 50
            comments plus their thread roots, as before.
        offset: With ``full_history``, the position of the first comment to
            return. Pass the previous page's ``next_offset``. Must be 0
            without ``full_history``.
        limit: With ``full_history``, how many comments to return, up to
            200; ``0`` (the default) means 100. Must be 0 without
            ``full_history``.

    Each comment carries ``in_reply_to_id``: the id of the comment it replies
    to, or ``None`` for a thread's root comment, and ``thread_root_id``: the
    id of its thread's root, the id to pass to ``github_pr_reply``. Each root comment also
    carries its thread's state: ``thread_comment_count``,
    ``thread_last_author`` and ``thread_answered``. ``thread_answered`` is
    ``True`` only when the thread has a reply after its root and its latest
    comment ends with the marker ``github_pr_reply`` appends to every reply, and
    ``False`` otherwise. It is never decided by the login: agents post through
    the owner's account (reported as ``agent_login``), so the owner's own
    comments share it. An unresolved thread with ``thread_answered=False`` is
    one that still needs a response.

    Returns:
        dict with ok, ``comments``, ``count``, ``agent_login``, ``total``
        (comments in the threads considered), ``truncated`` and
        ``complete``; or ok=False with error details. By default
        ``comments`` is the newest 50 plus the root of every thread they
        reach, newest first; when that leaves any out, ``truncated`` is
        True and ``omitted`` counts them. With ``full_history`` it is one
        page, with ``offset``, ``limit``, ``next_offset`` (``None`` on the
        last page), ``thread_count``, ``listing_version`` (pages whose
        versions differ come from different listings, since the history
        changed between them, and must be read again from offset 0), and on
        a truncated page
        ``omitted_before``/``omitted_after``; ``complete`` is True only when
        the page is the whole history. With companion PRs, each ``prs``
        entry carries its repository's ``agent_login`` and paging fields,
        the top-level ``agent_login`` is omitted when they differ, and the
        top-level ``truncated`` is True when any repository's is.
    """
    if not full_history and (offset or limit):
        return {"ok": False,
                "error": "offset and limit apply only with full_history=True"}
    bad_page = review_threads.check_page_request(
        offset, limit, review_threads.HISTORY_MAX_LIMIT)
    if bad_page:
        return bad_page
    owner, repo_name, pr_number, effective_branch, companions, primary_error, err = (
        _resolve_pr_listing(
            "github_pr_review_comments", pr_number, workstream_id, branch, org, repo))
    if err:
        return err
    if full_history:
        def fetch(o, r, n):
            return review_threads.fetch_review_history(
                o, r, n, include_resolved, offset, limit)
    else:
        def fetch(o, r, n):
            return review_threads.fetch_review_comments(o, r, n, include_resolved)
    return companion_prs.combine(
        "comments", owner, repo_name, pr_number, effective_branch, companions,
        fetch, primary_error=primary_error)


@mcp.tool()
def github_pr_reviews(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
    head_only: bool = False,
    offset: int = 0,
    limit: int = 0,
    author: str = "",
) -> dict:
    """Get the reviews submitted on a pull request, including their bodies.

    A pull-request review is a distinct object from both a review-thread
    comment (``github_pr_review_comments``) and an issue-style conversation
    comment (``github_pr_conversation``): it is the top-level verdict a
    reviewer submits (``APPROVED``, ``CHANGES_REQUESTED``, ``COMMENTED``),
    and its ``body`` carries any overview text written alongside that
    verdict. GitHub Copilot posts its per-round summary — "Changes
    recommended" / "Needs a closer look", with "Previously missed",
    "Resolved since last review", and "Suppressed comments" sections — only
    here, as a review body; it is invisible to the other two tools. Unlike
    review-thread comments, a review body has no resolved/unresolved state,
    so it never disappears once posted.

    Uses the REST ``GET /pulls/{pr}/reviews`` endpoint, paginated.

    When called without ``org``/``repo`` on a workstream with dependent
    repositories, the answer covers the branch's open PR in every repository
    — the primary one and each dependent repository's companion PR — and
    labels every item with its ``repo`` and ``pr_number``; ``count`` is the
    total and ``prs`` gives each repository's PR and its own count.

    Args:
        pr_number: The PR number in the primary repository. ``0`` (the
            default) looks up the branch's open PR there.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint (used for repo resolution and PR lookup).
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.
        head_only: When True, only reviews whose ``commit_id`` matches the
            PR's current head commit are returned (the same PR lookup
            ``github_pr_check_status`` uses to find the head SHA). Defaults
            to False, which returns every review ever submitted, including
            ones left on since-superseded commits.
        offset: Position, in the newest-first listing, of the first review
            to return. Pass the previous page's ``next_offset``. Defaults
            to 0.
        limit: How many reviews to return, up to 100. ``0`` (the default)
            returns every review from ``offset`` on, as before.
        author: When set, only reviews by this login (case-insensitive)
            are listed, and ``total`` counts only those.

    Returns:
        dict with ok=True, a ``reviews`` list (newest first, each with
        id, user, state, submitted_at, commit_id, and body — verbatim
        except for stripped ``<picture>`` badge markup), ``count``,
        ``total`` (reviews matching the filters), ``offset``, ``limit``
        (the page size asked for; ``0`` means every review from ``offset``),
        ``next_offset`` (``None`` on the last page), ``complete`` and
        ``truncated``; a truncated page also carries ``omitted_before`` and
        ``omitted_after``. Or ok=False with error details.
    """
    bad_page = review_threads.check_page_request(offset, limit, REVIEWS_MAX_LIMIT)
    if bad_page:
        return bad_page
    owner, repo_name, pr_number, effective_branch, companions, primary_error, err = (
        _resolve_pr_listing(
            "github_pr_reviews", pr_number, workstream_id, branch, org, repo))
    if err:
        return err
    return companion_prs.combine(
        "reviews", owner, repo_name, pr_number, effective_branch, companions,
        lambda o, r, n: _fetch_reviews(o, r, n, head_only, offset, limit, author),
        primary_error=primary_error)


REVIEWS_MAX_LIMIT = 100
"""The largest ``limit`` ``github_pr_reviews`` accepts in one call."""


def _fetch_reviews(owner: str, repo: str, pr_number: int, head_only: bool,
                   offset: int = 0, limit: int = 0, author: str = "") -> dict:
    """Read one page of the reviews submitted on one pull request.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: The PR number.
        head_only: Keep only reviews of the PR's current head commit.
        offset: Position of the first review of the page.
        limit: Size of the page; ``0`` means every review from ``offset``.
        author: Keep only reviews by this login (case-insensitive) when set.

    Returns:
        ``{"ok": True, "reviews": [...], "count": n, "limit": limit}``
        (newest first) plus
        :func:`review_threads.page_fields`, or an error dict.
    """
    head_sha = ""
    if head_only:
        pr_data = server._github_request("GET", f"/repos/{owner}/{repo}/pulls/{pr_number}")
        if isinstance(pr_data, dict) and pr_data.get("ok") is False:
            return pr_data
        if not isinstance(pr_data, dict):
            return {"ok": False, "error": "Unexpected response fetching PR"}
        head_sha = pr_data.get("head", {}).get("sha", "")

    all_reviews = server._list_pr_reviews(owner, repo, pr_number)
    if not isinstance(all_reviews, list):
        return all_reviews

    reviews = []
    for r in all_reviews:
        commit_id = r.get("commit_id")
        if head_only and commit_id != head_sha:
            continue
        login = (r.get("user") or {}).get("login")
        if author and (login or "").lower() != author.lower():
            continue
        reviews.append({
            "id": r.get("id"),
            "user": (r.get("user") or {}).get("login"),
            "state": r.get("state"),
            "submitted_at": r.get("submitted_at"),
            "commit_id": commit_id,
            "body": _strip_picture_badges(r.get("body", "")),
        })

    reviews.sort(key=lambda r: r.get("submitted_at") or "", reverse=True)
    page = reviews[offset:offset + limit] if limit else reviews[offset:]
    result = {"ok": True, "reviews": page, "count": len(page), "limit": limit,
              **review_threads.page_fields(len(reviews), offset, len(page))}
    if author:
        result["author"] = author
    return result

@mcp.tool()
def github_pr_conversation(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Get the conversation (issue comments) on a pull request.

    This is the third of three distinct comment surfaces on a PR: review
    bodies (``github_pr_reviews``), review-thread comments
    (``github_pr_review_comments``), and this one — the issue-style
    conversation thread, where a reviewer's top-level "LGTM" or a bot's
    plain-text status update lands, but never a Copilot review overview.

    When called without ``org``/``repo`` on a workstream with dependent
    repositories, the answer covers the branch's open PR in every repository
    — the primary one and each dependent repository's companion PR — and
    labels every item with its ``repo`` and ``pr_number``; ``count`` is the
    total and ``prs`` gives each repository's PR and its own count.

    Args:
        pr_number: The PR number in the primary repository. ``0`` (the
            default) looks up the branch's open PR there.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint (used for repo resolution and PR lookup).
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        List of conversation comments.
    """
    owner, repo_name, pr_number, effective_branch, companions, primary_error, err = (
        _resolve_pr_listing(
            "github_pr_conversation", pr_number, workstream_id, branch, org, repo))
    if err:
        return err
    return companion_prs.combine(
        "comments", owner, repo_name, pr_number, effective_branch, companions,
        _fetch_conversation, primary_error=primary_error)


def _fetch_conversation(owner: str, repo: str, pr_number: int) -> dict:
    """Read the issue-style conversation comments of one pull request.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: The PR number.

    Returns:
        ``{"ok": True, "comments": [...], "count": n}`` or an error dict.
    """
    result = server._github_request("GET", f"/repos/{owner}/{repo}/issues/{pr_number}/comments")
    if isinstance(result, list):
        comments = []
        for c in result:
            comments.append({
                "id": c.get("id"),
                "body": c.get("body"),
                "user": c.get("user", {}).get("login"),
                "created_at": c.get("created_at"),
            })
        return {"ok": True, "comments": comments, "count": len(comments)}
    return result

@mcp.tool()
def github_pr_reply(
    comment_id: int,
    body: str,
    pr_number: int,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Reply to a pull request review comment, inside the reviewer's thread.

    The reply is created with GitHub's reply endpoint, so it is nested under
    the thread's root comment. When ``comment_id`` is itself a reply, it is
    resolved to the root of its thread first. Answer a review thread only
    with this tool, never by creating a new review comment at the same path
    and line. The posted body ends with a hidden marker that records the
    thread as answered by an agent (``thread_answered`` in
    ``github_pr_review_comments``); a comment posted any other way, even
    under the same login, leaves the thread unanswered.

    Args:
        comment_id: The ID of any comment in the thread being answered;
            normally the thread's root comment.
        body: The reply text.
        pr_number: The PR number.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        ``{"ok": True, "id": ..., "in_reply_to_id": root_id}``, or ok=False
        with error details, including when GitHub did not thread the reply.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo)
    if err:
        return err

    blocked = private_link_incident.guard(
        server, "github_pr_reply", f"{owner}/{repo} PR #{pr_number} review reply",
        body=body)
    if blocked:
        return blocked

    server._audit("github_pr_reply", comment_id=comment_id, pr_number=pr_number)

    return review_threads.reply_in_thread(owner, repo, pr_number, comment_id, body)

@mcp.tool()
def github_pr_comment(
    pr_number: int,
    body: str,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Post a top-level comment on a pull request's conversation.

    The write counterpart of ``github_pr_conversation``: the comment lands in
    the issue-style conversation thread, not in a review thread (answer a
    review thread with ``github_pr_reply``) and not in the description (that
    is ``github_update_pr``). Use it to leave a note for the people and the
    review rounds on a PR when there is no thread to reply to.

    The body is screened before anything reaches GitHub: a private link
    (a claude.ai page, a session id) or an attribution credit is refused, as
    for the other ``github_*`` write tools. The comment is refused when the
    workstream (or the round owning an explicit ``branch``) is archived: an
    archived round is read-only, as for ``github_update_pr``. Direct
    ``org``/``repo`` addressing is checked against the caller's workspace
    scope and carries no workstream to guard.

    Args:
        pr_number: The PR number. Must be a positive integer.
        body: The comment text. Must not be empty or only whitespace.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint used to resolve the repo.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        ``{"ok": True, "id": ..., "url": ..., "pr_number": ...}``, or ok=False
        with error details. Posting needs the org token's
        ``Pull requests: Read and write`` (or ``Issues: Read and write``)
        permission; a refusal names it.
    """
    server._require_scope("github")
    direct_addressing = bool(org and repo)
    if direct_addressing:
        server._require_org_in_scope(org)
    if isinstance(pr_number, bool) or not isinstance(pr_number, int) or pr_number <= 0:
        return {"ok": False, "error": "pr_number must be a positive integer"}
    if not isinstance(body, str) or not body.strip():
        return {"ok": False, "error": "body must not be empty or only whitespace"}

    blocked = private_link_incident.guard(
        server, "github_pr_comment", f"{org or ''}/{repo or ''} PR comment".strip("/"),
        body=body)
    if blocked:
        return blocked

    if not direct_addressing:
        archived_err = server._archived_round_error(
            "comment on a pull request", workstream_id, branch)
        if archived_err:
            return archived_err

    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo)
    if err:
        return err

    server._audit("github_pr_comment", pr_number=pr_number)
    result = server._github_request(
        "POST", f"/repos/{owner}/{repo}/issues/{pr_number}/comments", {"body": body})
    if isinstance(result, dict) and result.get("id"):
        return {"ok": True, "id": result["id"], "url": result.get("html_url"),
                "pr_number": pr_number}
    if isinstance(result, dict) and result.get("ok") is False:
        return result
    return {"ok": False, "error": "GitHub did not return the posted comment"}

@mcp.tool()
def github_list_open_prs(
    workstream_id: str = "",
    base: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """List open pull requests.

    Args:
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        base: Filter by base branch (e.g., "master"). If empty, lists all open PRs.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        List of open PRs.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, owner=org, repo=repo)
    if err:
        return err

    server._audit("github_list_open_prs", base=base)

    path = f"/repos/{owner}/{repo}/pulls?state=open"
    if base:
        path += f"&base={quote(base, safe='/')}"

    result = server._github_request("GET", path)
    if isinstance(result, list):
        prs = []
        for pr in result:
            prs.append({
                "number": pr.get("number"),
                "title": pr.get("title"),
                "url": pr.get("html_url"),
                "head": pr.get("head", {}).get("ref"),
                "base": pr.get("base", {}).get("ref"),
                "user": pr.get("user", {}).get("login"),
                "created_at": pr.get("created_at"),
            })
        return {"ok": True, "prs": prs, "count": len(prs)}
    return result

@mcp.tool()
def github_create_pr(
    title: str,
    body: str,
    workstream_id: str = "",
    base: str = "",
    head: str = "",
    request_copilot_review: bool = False,
    org: str = "",
    repo: str = "",
) -> dict:
    """Create a pull request.

    Args:
        title: PR title.
        body: PR description.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        base: Base branch (default: the workstream's baseBranch, else the
            repository's default branch as GitHub reports it).
        head: Head branch (default: workstream's defaultBranch).
        request_copilot_review: If true, automatically request a Copilot review
            after creating the PR.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        The created PR details, including copilot_review_requested if applicable.
    """
    server._require_scope("github")
    direct_addressing = bool(org and repo)
    if direct_addressing:
        server._require_org_in_scope(org)
    owner, repo, default_branch, err = server._resolve_github_repo(
        workstream_id=workstream_id, owner=org, repo=repo)
    if err:
        return err

    # Direct org/repo addressing bypasses workstream resolution (see the org
    # parameter docs): the PR targets the named repository, not a workstream's
    # branch, and is scoped only by the org gate above. So the caller's
    # workstream_id/token — which may belong to an archived round or an
    # unrelated repository — must not gate it (nor supply a baseBranch). Only
    # when addressing is not direct does the workstream context apply, and
    # only then is the archived read-only guard relevant.
    effective_ws = "" if direct_addressing else (
        workstream_id or server._get_token_workstream_id() or "")
    ws = server._find_workstream(effective_ws) if effective_ws else None

    # Archived workstreams are read-only. Resolving an archived workstream's
    # ownership now succeeds (see _find_workstream), so creating a PR from its
    # default branch — a new artifact raised against the frozen round — must be
    # refused here, as project_commit_plan and project_verify_branch already are.
    # Direct org/repo addressing carries no workstream to guard (effective_ws is
    # empty and _archived_workstream_error short-circuits); the review-interaction
    # tools stay unguarded so an archived round's PR can still be reviewed.
    # Pass the already-resolved ``ws`` so the guard reads its archived flag
    # directly: without it the guard re-fetches through _find_workstream, and a
    # transient controller failure on that second lookup returns None, which
    # the guard would read as "not archived" and let the PR through on the
    # already-known archived round.
    archived_err = server._archived_workstream_error(
        "create a pull request", effective_ws, ws=ws)
    if archived_err:
        return archived_err
    # An explicit head is the branch the PR is raised from, so a live
    # workstream must not carry a new PR from another round's archived branch
    # in the same repository.
    if ws and head and head != ws.get("defaultBranch"):
        archived_err = server._archived_branch_error(
            "create a pull request", ws.get("repoUrl", ""), head)
        if archived_err:
            return archived_err

    effective_base = (base or (ws or {}).get("baseBranch", "")
                      or github_api.default_branch(owner, repo))
    effective_head = head or default_branch

    if not effective_head:
        return {"ok": False, "error": "head branch is required"}

    blocked = private_link_incident.guard(
        server, "github_create_pr", f"{owner}/{repo} new PR",
        title=title, body=body)
    if blocked:
        return blocked

    server._audit("github_create_pr", title=title, base=effective_base, head=effective_head)

    result = server._github_request("POST", f"/repos/{owner}/{repo}/pulls", {
        "title": title,
        "body": body,
        "base": effective_base,
        "head": effective_head,
    })

    if result.get("number"):
        pr_number = result["number"]
        response = {
            "ok": True,
            "number": pr_number,
            "url": result.get("html_url"),
            "title": result.get("title"),
        }

        if request_copilot_review:
            copilot_result = server._request_copilot_review(owner, repo, pr_number)
            response["copilot_review_requested"] = copilot_result.get("ok", False)
            if not copilot_result.get("ok"):
                response["copilot_review_error"] = copilot_result.get("error")

        return response
    return result

def _normalise_pr_field(field: str, value: str) -> str:
    """Canonicalise a PR field for the did-the-edit-happen comparison.

    GitHub rewrites CRLF to LF when it stores either field, so that is folded
    for both. GitHub also trims surrounding whitespace from a *title* (but
    never from a body), so only the title is stripped. The body is left
    otherwise intact: stripping both sides would let a silently ignored PATCH
    of ``" Body "`` pass as applied when the stored body is ``"Body"``, which
    is exactly the false-success the comparison exists to catch.

    Args:
        field: The field name — ``"title"`` or ``"body"``. Comes first so the
            comparison knows which canonicalisation to apply to ``value``.
        value: The field value, possibly ``None``.

    Returns:
        The normalised value; empty string when ``value`` is falsy.
    """
    normalised = (value or "").replace("\r\n", "\n")
    return normalised.strip() if field == "title" else normalised

@mcp.tool()
def github_update_pr(
    pr_number: int = 0,
    title: Optional[str] = None,
    body: Optional[str] = None,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Change the title and/or description of an existing pull request.

    Only the title and the description can be changed; the request never
    carries state, base, maintainer_can_modify, labels or any other field.
    A field left unset (``None``) is not changed. Use this to correct a pull
    request whose title or description no longer matches the branch.

    The edit is refused when the workstream (or the round owning an explicit
    ``branch``) is archived: an archived round is read-only, as for
    ``github_create_pr``. Direct ``org``/``repo`` addressing is not guarded.

    Args:
        pr_number: The PR number. When omitted (``0``), the open PR for the
            workstream/branch is looked up automatically, the same way
            ``github_request_copilot_review`` does. A negative number is
            rejected.
        title: New PR title. ``None`` (the default) leaves the title
            unchanged; an empty or whitespace-only title is rejected because
            GitHub requires a non-empty title.
        body: New PR description. ``None`` (the default) leaves the
            description unchanged; pass an empty string to clear it.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint used both to resolve the repo and, when
            ``pr_number`` is omitted, to look up the open PR.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate. With direct
            addressing a ``branch`` is required when ``pr_number`` is omitted.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        dict with ok=True, number, url, title and updated_fields (the names
        of the fields that were sent) on success; ok=False with error details
        on failure.
    """
    server._require_scope("github")
    direct_addressing = bool(org and repo)
    if direct_addressing:
        server._require_org_in_scope(org)

    if isinstance(pr_number, bool) or not isinstance(pr_number, int) or pr_number < 0:
        return {"ok": False, "error": "pr_number must be a non-negative integer"}
    if title is not None and not title.strip():
        return {"ok": False, "error": "title must not be empty or only whitespace"}
    payload = {}
    # None means "leave unchanged"; an empty-string body is sent so it can
    # clear the description on purpose.
    if title is not None:
        payload["title"] = title
    if body is not None:
        payload["body"] = body
    if not payload:
        return {
            "ok": False,
            "error": "nothing to update: pass a title, a body, or both",
        }

    blocked = private_link_incident.guard(
        server, "github_update_pr", f"{org or ''}/{repo or ''} PR update".strip("/"),
        title=payload.get("title"), body=payload.get("body"))
    if blocked:
        return blocked

    # An archived round is read-only, and its pull request's title and
    # description are part of that frozen record, so the same guards as
    # github_create_pr apply. Direct org/repo addressing carries no
    # workstream and is scoped only by the org gate above.
    if not direct_addressing:
        archived_err = server._archived_round_error(
            "update a pull request", workstream_id, branch)
        if archived_err:
            return archived_err

    owner, repo, effective_pr, err = server._resolve_effective_pr(
        pr_number=pr_number, workstream_id=workstream_id, branch=branch,
        org=org, repo=repo)
    if err:
        return err

    updated_fields = sorted(payload)
    server._audit("github_update_pr", pr_number=effective_pr, fields=updated_fields)

    result = server._github_request(
        "PATCH", f"/repos/{owner}/{repo}/pulls/{effective_pr}", payload)
    if result.get("number"):
        # A proxy that does not forward PATCH answers with the unchanged PR
        # (HTTP 200), so success is reported only when the response shows
        # every sent field with its new value. The comparison is
        # field-specific: a title is folded to LF and trimmed (GitHub trims
        # titles), a body is only folded to LF and never trimmed, so a
        # whitespace-only body edit answered as a GET is still caught.
        unchanged = [
            field for field in updated_fields
            if _normalise_pr_field(field, result.get(field))
            != _normalise_pr_field(field, payload[field])
        ]
        if unchanged:
            return {
                "ok": False,
                "error": ("GitHub responded but the pull request still shows the "
                          "old " + ", ".join(unchanged) + "; the edit did not take effect"),
                "number": result["number"],
                "returned": {field: result.get(field) for field in unchanged},
            }
        return {
            "ok": True,
            "number": result["number"],
            "url": result.get("html_url"),
            "title": result.get("title"),
            "updated_fields": updated_fields,
        }
    # An API error (ok=False) is propagated as-is. Any other response without a
    # PR object — a 204/no-body that _github_request reports as {"ok": True,
    # "status": 204}, or any other bodyless success — cannot confirm the edit,
    # so it is reported as a failure rather than a false success.
    if isinstance(result, dict) and result.get("ok") is False:
        return result
    return {
        "ok": False,
        "error": ("GitHub did not return the updated pull request, so the edit "
                  "could not be confirmed"),
        "returned": result,
    }

@mcp.tool()
def github_request_copilot_review(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Request a GitHub Copilot automated code review on a pull request.

    Uses the REST ``POST /repos/{owner}/{repo}/pulls/{n}/requested_reviewers``
    endpoint with the bot's login string (``copilot-pull-request-reviewer``).
    The GraphQL ``requestReviews`` mutation cannot be used because its
    ``userIds`` field only accepts User-type node IDs — Copilot is a Bot
    and its node ID (``BOT_kgDOC9w8XQ``) is rejected with "Could not
    resolve to User node with the global id of 'BOT_...'.".

    When the requesting account is out of Copilot quota, GitHub accepts the
    request but posts a refusal ("insufficient remaining quota") as the review
    body instead of running a review. This tool detects that and returns
    ``ok=False`` with ``quota_exceeded=True`` rather than claiming success, so
    a caller does not treat the PR as reviewed or wait for a review that will
    not come.

    Args:
        pr_number: Pull request number. If omitted, the open PR for the
            workstream/branch is looked up automatically.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        branch: Branch hint used to find the PR when pr_number is not given.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``. Bypasses workstream resolution; scoped tokens are
            checked against this org via the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        dict with ok=True on success; ok=False with error details on failure,
        and additionally ``quota_exceeded=True`` when Copilot declined the
        review for lack of quota.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)

    owner, repo, effective_pr, err = server._resolve_effective_pr(
        pr_number=pr_number, workstream_id=workstream_id, branch=branch,
        org=org, repo=repo)
    if err:
        return err

    server._audit("github_request_copilot_review", pr_number=effective_pr)

    return server._request_copilot_review(owner, repo, effective_pr)

@mcp.tool()
def github_read_file(
    path: str,
    workstream_id: str = "",
    repo_url: str = "",
    branch: str = "",
    ref: str = "",
) -> dict:
    """Read any file from a GitHub repository.

    Fetches file content via the GitHub Contents API, routed through the
    FlowTree controller proxy for authentication. The repository is
    resolved from the workstream or supplied explicitly via ``repo_url``.

    Returns the file content as text. Binary files that cannot be decoded
    as UTF-8 are rejected with a clear error. Files larger than 1 MB are
    rejected to prevent accidental large pulls — use grep tools or read
    specific line ranges for large files.

    Args:
        path: File path within the repository (e.g. ``docs/README.md``).
        workstream_id: Workstream to resolve the repository from. When
            both ``workstream_id`` and ``repo_url`` are empty, the
            resolver falls back to local-git detection (useful when the
            server runs against a developer checkout).
        repo_url: Explicit GitHub repository URL (e.g.
            ``https://github.com/owner/repo``). Overrides workstream
            resolution when provided. Scoped tokens are checked against
            the parsed owner via the workspace scope gate.
        branch: Branch to read from. Defaults to the workstream's
            ``defaultBranch`` when available, otherwise the repo's
            default branch. Ignored when ``ref`` is provided.
        ref: Git ref to read at (branch, tag, or commit SHA). Takes
            precedence over ``branch`` when both are provided.

    Returns:
        Dictionary with file content, path, ref, sha, and repo.
    """
    server._require_scope("github")
    err = server._check_short_strings(
        path=path, workstream_id=workstream_id, branch=branch, ref=ref,
    )
    if err:
        return err
    if not path:
        return {"ok": False, "error": "path is required"}

    server._audit("github_read_file", path=path, workstream_id=workstream_id,
           branch=branch, ref=ref)

    # Resolve owner/repo
    if repo_url:
        owner_repo = server._extract_owner_repo(repo_url)
        if not owner_repo:
            return {"ok": False, "error": f"Cannot parse owner/repo from: {repo_url}"}
        owner, repo = owner_repo
        server._require_org_in_scope(owner)
        server._current_github_org.set(owner)
        effective_branch = branch
    else:
        owner, repo, effective_branch, err = server._resolve_github_repo(
            workstream_id=workstream_id, branch=branch,
        )
        if err:
            return err

    effective_ref = ref or effective_branch
    ref_suffix = f"?ref={quote(effective_ref, safe='')}" if effective_ref else ""

    result = server._github_request(
        "GET",
        f"/repos/{owner}/{repo}/contents/{quote(path, safe='/')}{ref_suffix}",
    )

    if isinstance(result, dict) and result.get("ok") is False:
        result.setdefault("next_steps", [
            f"Verify the file exists at '{path}' on the specified ref/branch",
            "Check the repo_url or workstream_id is correct",
        ])
        return result

    # The GitHub Contents API returns a JSON array (not a dict) when the
    # supplied path refers to a directory. Surface this explicitly rather
    # than reporting a misleading "Unexpected response".
    if isinstance(result, list):
        return {
            "ok": False,
            "error": (
                f"Path '{path}' refers to a directory, not a file"
            ),
            "repo": f"{owner}/{repo}",
            "next_steps": [
                "Pass a specific file path within the directory",
                "Use git/grep tools to enumerate directory contents",
            ],
        }

    if not isinstance(result, dict):
        return {
            "ok": False,
            "error": "Unexpected response from GitHub Contents API",
        }

    # Enforce size limit before decoding
    file_size = result.get("size", 0)
    if file_size > server._GITHUB_READ_FILE_SIZE_LIMIT:
        return {
            "ok": False,
            "error": (
                f"File '{path}' is {file_size:,} bytes, which exceeds the 1 MB "
                "limit. Use grep tools or read specific line ranges instead."
            ),
            "size": file_size,
            "repo": f"{owner}/{repo}",
        }

    # Decode content
    content_b64 = result.get("content", "")
    encoding = result.get("encoding", "")
    if encoding == "base64" and content_b64:
        # GitHub wraps base64 output in newlines; strip them before decoding.
        try:
            raw_bytes = base64.b64decode(content_b64.replace("\n", ""))
        except (binascii.Error, ValueError) as exc:
            return {
                "ok": False,
                "error": (
                    f"Failed to decode base64 content for '{path}': {exc}"
                ),
                "repo": f"{owner}/{repo}",
            }
        try:
            content = raw_bytes.decode("utf-8")
        except UnicodeDecodeError:
            return {
                "ok": False,
                "error": (
                    f"File '{path}' appears to be binary and cannot be returned "
                    "as text. Fetch it directly from the repository instead."
                ),
                "size": file_size,
                "repo": f"{owner}/{repo}",
            }
    else:
        content = content_b64

    return {
        "ok": True,
        "path": result.get("path", path),
        "repo": f"{owner}/{repo}",
        "ref": effective_ref or "(default branch)",
        "sha": result.get("sha", ""),
        "size": file_size,
        "content": content,
    }

@mcp.tool()
def github_pr_check_status(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Check CI pipeline status for a pull request.

    Fetches the PR's current HEAD commit SHA, then retrieves workflow runs
    and check runs for that exact commit. This answers whether the CI
    pipeline has run for the latest commit and whether it passed.

    The ``pipeline_current`` flag in the response indicates whether a
    readable signal targets the PR's HEAD commit SHA — a workflow run
    matching that SHA, or, on the degraded path, a combined commit status
    (which is always queried for the HEAD commit). If False, the run
    results shown are for an older commit.

    ``overall_status`` describes CI alone: "success" is not "ready to merge".
    Read ``merge_readiness`` for that, never a "ci: ready for review" label
    alone. It is the same derivation ``github_pr_labels`` returns, from the
    draft flag, the ``ci:`` labels, these runs, the unresolved review threads
    and any companion PR: ``plan_awaiting_launch`` (a draft plan awaiting the
    owner's approval, however green), ``implementation_in_progress``,
    ``ci_in_progress``, ``blocked``, ``ready_to_merge`` (not a draft, CI
    passed on the head, no unresolved thread on the PR or a companion PR), or
    ``merged``/``closed``. ``merge_blockers`` gives the reasons.

    Run-level status can lag per-job state while a pipeline is executing;
    for the authoritative per-job breakdown of any run listed here, use
    ``github_workflow_run_status`` with the run id.

    Args:
        pr_number: Pull request number. If omitted, the open PR for the
            workstream/branch is looked up automatically.
        workstream_id: Workstream to resolve repo from. Defaults to token
            context.
        branch: Branch hint used to find the PR when pr_number is not
            given. Defaults to the workstream's defaultBranch.
        org: GitHub org (owner) to address directly. Must be passed
            together with ``repo``. Bypasses workstream resolution;
            scoped tokens are checked against this org via the workspace
            scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        Dictionary with pr_number, head_sha, pipeline_current flag,
        overall_status, workflow_runs list, check_runs list,
        merge_readiness, merge_blockers, unresolved_threads and
        companion_prs. Failed check runs include html_url and details_url for
        log access.

        Settled, do not re-derive: check runs cannot be read on a private
        repository with the org's fine-grained personal access token.
        GitHub serves that endpoint only to GitHub App tokens (or to anyone
        for public resources), and that token type has no "Checks"
        permission, so this is expected and is not a token setting. Never
        advise granting a "Checks" permission. There, ``overall_status`` is
        judged from the head's workflow runs and the jobs of each (listed
        under ``workflow_jobs``) and, where readable, the combined commit
        status; ``ci_source`` says which signal was used (``check_runs``,
        ``workflow_jobs``, ``workflow_runs``, ``commit_status`` or ``none``)
        and ``ci_source_note`` why. The unavailable check runs are not an
        error and do not make the result partial. A skipped or missing
        required check of the base branch, or a pass with no workflow run on
        the head commit, is ``unconfirmed``, and ``unconfirmed`` lists why.

        Any other sub-request that fails does not fail the whole call: the
        result answers ok=True with what was readable, ``partial: true`` and
        an ``errors`` dict; a refusal for lack of a token permission names
        the permission (only one that exists for the token type, see
        ``github_permissions``), the endpoint and the repository.
        ``overall_status`` is ``unknown`` only when no signal could be read.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    owner, repo, effective_branch, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo,
    )
    if err:
        return err

    server._audit("github_pr_check_status", pr_number=pr_number,
           workstream_id=workstream_id, branch=effective_branch)

    # Resolve PR number and head SHA
    effective_pr = pr_number
    head_sha = ""
    pr_branch = effective_branch

    if effective_pr:
        pr_data = server._github_request("GET", f"/repos/{owner}/{repo}/pulls/{effective_pr}")
        if isinstance(pr_data, dict) and pr_data.get("ok") is False:
            return pr_data
        if isinstance(pr_data, dict):
            head_sha = pr_data.get("head", {}).get("sha", "")
            pr_branch = pr_data.get("head", {}).get("ref", effective_branch)
    else:
        if not effective_branch:
            return {
                "ok": False,
                "error": "pr_number or branch is required to look up the PR",
                "next_steps": [
                    "Pass pr_number explicitly",
                    "Or supply workstream_id/branch so the open PR can be found",
                ],
            }
        pr_data, lookup_err = _open_pr_detail(owner, repo, effective_branch)
        if lookup_err:
            return lookup_err
        effective_pr = pr_data.get("number")
        head_sha = pr_data.get("head", {}).get("sha", "")
        pr_branch = pr_data.get("head", {}).get("ref", effective_branch)

    if not head_sha:
        return {"ok": False, "error": "Could not determine PR head commit SHA"}

    head = github_check_status.read_head(
        owner, repo, head_sha, merge_readiness.base_ref(pr_data))
    overall = head["overall_status"]
    partial_errors = head["errors"]
    readiness = merge_readiness.assess(
        owner, repo, pr_data, workstream_id, org, head_ci=head)

    next_steps: list = []
    if overall == "no_runs":
        next_steps = [
            "No workflow runs found; the pipeline may not be configured or "
            "hasn't triggered yet",
        ]
    elif overall == "stale":
        next_steps = [
            "The latest workflow run targets an older commit; push a new "
            "commit or manually re-run CI to update the status",
        ]
    elif overall == "failure":
        next_steps = [
            "Review failed check runs above for error details",
            "Use the html_url or details_url links to view full logs",
        ]
    elif overall == "success":
        next_steps = ["All checks passed on the head commit; read "
                      "merge_readiness for whether the PR can be merged"]
    elif overall == "pending":
        next_steps = ["CI is still running; check back later"]
    elif overall == "unknown":
        next_steps = [
            "CI status could not be read; see 'errors' for the failed "
            "request(s) and confirm the token's permissions on this repository",
        ]
    elif overall == github_check_status.UNCONFIRMED:
        next_steps = ["No job failed, but a pass cannot be confirmed: "
                      + "; ".join(head["unconfirmed"])]
    next_steps += [f"Grant the org's GitHub token '{e['missing_permission']}' on "
                   f"{e['repository']} (needed by {e['endpoint']}); this is a "
                   "token setting, retrying will not help"
                   for e in partial_errors.values()
                   if isinstance(e, dict) and e.get("permission_error")]

    result = {
        "ok": True,
        "pr_number": effective_pr,
        "repo": f"{owner}/{repo}",
        "head_sha": head_sha,
        "branch": pr_branch,
        "pipeline_current": head["pipeline_current"],
        "overall_status": overall,
        "workflow_runs": head["workflow_runs"],
        "check_runs": head["check_runs"],
        "ci_source": head["ci_source"],
        "next_steps": next_steps,
        **({"ci_source_note": head["ci_source_note"]} if head["ci_source_note"] else {}),
        **readiness,
    }
    # A partial result still answers ok=True (the workflow runs and/or commit
    # status were read); the failed sub-requests are surfaced under 'errors'
    # so the caller sees the status is incomplete and why.
    if "workflow_jobs" in head:
        result["workflow_jobs"] = head["workflow_jobs"]
    if head["unconfirmed"]:
        result["unconfirmed"] = head["unconfirmed"]
    if partial_errors:
        result["partial"] = True
        result["errors"] = partial_errors
    return result

def _open_pr_detail(owner: str, repo: str, branch: str) -> tuple:
    """The detail payload of the open PR for ``branch``.

    The by-branch lookup reads GitHub's pull-request listing, whose entries
    lack the detail-only ``mergeable``/``mergeable_state`` fields that
    ``merge_readiness`` needs, so the PR it finds is fetched again by number.

    Args:
        owner: Repository owner.
        repo: Repository name.
        branch: The PR's head branch.

    Returns:
        ``(pr, None)`` with the detail payload, or ``(None, error_dict)`` when
        the lookup fails, no open PR exists, or the detail cannot be fetched.
    """
    lookup = server._find_open_pr_by_branch(owner, repo, branch)
    if not lookup.get("ok"):
        return None, lookup
    if not lookup.get("found"):
        return None, {
            "ok": False,
            "error": f"No open PR found for branch '{branch}'",
            "next_steps": ["Pass pr_number explicitly if the PR is closed"],
        }
    number = lookup["pr"].get("number")
    detail = server._github_request("GET", f"/repos/{owner}/{repo}/pulls/{number}")
    if isinstance(detail, dict) and detail.get("ok") is False:
        return None, detail
    if not isinstance(detail, dict):
        return None, {"ok": False, "error": "Unexpected response fetching PR"}
    return detail, None


@mcp.tool()
def github_pr_labels(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Read a pull request's labels, draft status, merge state and readiness.

    To decide whether a PR is ready to merge, read ``merge_readiness``, never
    a ``ci:`` label alone. A label is written from CI runs and can be stale;
    "ci: ready for review" says nothing about a draft, unresolved review
    threads or a companion PR. ``merge_readiness`` is derived on every call
    from the draft flag, the ``ci:`` labels, the CI runs on the head commit,
    the unresolved review threads and, for a workstream with dependent
    repositories, each companion PR (its draft flag, labels, mergeability,
    head CI and threads):

    - ``plan_awaiting_launch``: a draft, i.e. a plan awaiting the owner's
      approval, however green its CI. Never report it as ready to merge;
      marking it ready for review approves it and launches implementation.
    - ``implementation_in_progress``: "ci: implementing", an agent is
      implementing the approved plan.
    - ``ci_in_progress``: nothing blocks it yet, but CI or the labeller's
      stage is still running, or the labeller has not given it a "ci:"
      stage yet.
    - ``blocked``: failing, missing or partly unreadable CI, an unresolved
      review thread, a merge conflict, GitHub's ``blocked`` mergeable state,
      "ci: needs attention"/"ci: review limit"/"ci: stalled", or a companion
      PR that is a draft, failing, labelled, conflicted or has open threads.
    - ``ready_to_merge``: not a draft, labelled "ci: ready for review", CI
      passed on the head commit and no unresolved review thread on the PR or
      any companion PR.
    - ``merged`` / ``closed``: no longer open.

    ``merge_blockers`` gives the reasons in words. Strictly read-only: it
    reports labels and never adds, removes, or edits them.

    Settled, do not re-derive: on a private repository check runs cannot be
    read with the org's fine-grained personal access token (GitHub serves
    them only to GitHub App tokens; that token type has no "Checks"
    permission). This is expected, not a token setting; never advise granting
    a "Checks" permission. CI there is judged from the head commit's workflow
    runs and their jobs, as ``github_pr_check_status`` describes.

    Because the PR is fetched by number, this is also the exact lookup for
    whether a given pull request was merged, into which branch and when.
    Unlike ``github_pr_find``, which searches by head branch, it answers
    correctly for a pull request opened from a fork and for a head branch
    name that more than one pull request has used.

    Fetches the PR by number, or looks it up for the workstream/branch when
    ``pr_number`` is omitted (the same open-PR lookup
    ``github_pr_check_status`` uses).

    Args:
        pr_number: Pull request number. If omitted, the open PR for the
            workstream/branch is looked up automatically.
        workstream_id: Workstream to resolve repo from. Defaults to token
            context.
        branch: Branch hint used to find the PR when pr_number is not
            given. Defaults to the workstream's defaultBranch.
        org: GitHub org (owner) to address directly. Must be passed
            together with ``repo``. Bypasses workstream resolution;
            scoped tokens are checked against this org via the workspace
            scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        dict with ok=True, pr_number, repo, draft (bool, or None when
        GitHub did not report it as a boolean), state, merged
        (bool), merged_at (GitHub's timestamp, or None when not merged),
        base_branch, labels (a list of label names), label_details (a list
        of {name, color, description} dicts), head_branch, head_sha,
        merge_readiness, merge_blockers, unresolved_threads (None when not
        read) and companion_prs (each companion PR read for readiness); or
        ok=False with error details.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    owner, repo, effective_branch, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo,
    )
    if err:
        return err

    server._audit("github_pr_labels", pr_number=pr_number,
           workstream_id=workstream_id, branch=effective_branch)

    effective_pr = pr_number
    if effective_pr:
        pr_data = server._github_request(
            "GET", f"/repos/{owner}/{repo}/pulls/{effective_pr}")
        if isinstance(pr_data, dict) and pr_data.get("ok") is False:
            return pr_data
        if not isinstance(pr_data, dict):
            return {"ok": False, "error": "Unexpected response fetching PR"}
    else:
        if not effective_branch:
            return {
                "ok": False,
                "error": "pr_number or branch is required to look up the PR",
                "next_steps": [
                    "Pass pr_number explicitly",
                    "Or supply workstream_id/branch so the open PR can be found",
                ],
            }
        pr_data, lookup_err = _open_pr_detail(owner, repo, effective_branch)
        if lookup_err:
            return lookup_err
        effective_pr = pr_data.get("number")

    raw_labels = pr_data.get("labels")
    label_details = [{
        "name": label.get("name"),
        "color": label.get("color"),
        "description": label.get("description"),
    } for label in (raw_labels if isinstance(raw_labels, list) else [])
        if isinstance(label, dict)]
    raw_draft = pr_data.get("draft")

    head = pr_data.get("head", {}) or {}
    base = pr_data.get("base", {}) or {}
    return {
        "ok": True,
        "pr_number": effective_pr,
        "repo": f"{owner}/{repo}",
        "draft": raw_draft if isinstance(raw_draft, bool) else None,
        "state": pr_data.get("state"),
        "merged": bool(pr_data.get("merged_at")),
        "merged_at": pr_data.get("merged_at"),
        "base_branch": base.get("ref"),
        "labels": [label["name"] for label in label_details],
        "label_details": label_details,
        "head_branch": head.get("ref"),
        "head_sha": head.get("sha"),
        **merge_readiness.assess(owner, repo, pr_data, workstream_id, org),
    }
