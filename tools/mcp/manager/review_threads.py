"""Pull-request review threads: reading them and replying inside them.

A review thread is a root comment anchored to a path and line plus the
replies GitHub nests under it. Two tools depend on that structure:

- ``github_pr_review_comments`` reads every thread and reports, for each
  comment, the comment it replies to (``in_reply_to_id``), and for each root
  comment whether the thread has been answered by an agent. By default it
  returns the newest comments (:func:`fetch_review_comments`); with
  ``full_history`` it pages through every comment of every thread
  (:func:`fetch_review_history`). Either way a response that leaves comments
  out says so with ``truncated`` and counts.
- ``github_pr_reply`` answers a thread. GitHub's reply endpoint
  (``POST /pulls/{n}/comments/{comment_id}/replies``) accepts only a thread's
  root comment, so a reply to a reply is first resolved to its root.

Whether a thread is answered is never decided by its latest author's login.
Agents post through the controller's token, which is the owner's own account,
so the owner's review comments and the agents' replies share one login, and a
login comparison would call every owner comment answered the moment it was
written. Instead every reply ``github_pr_reply`` posts ends with
:data:`AGENT_REPLY_MARKER`, a hidden HTML comment, and a thread is answered
only when it has a reply after its root and its latest comment ends with that
marker and was written by an account with write access (its
``authorAssociation`` is one of :data:`TRUSTED_ASSOCIATIONS`), so a commenter
who types the public marker cannot answer a thread (:func:`is_answered`). The same rule is implemented by
``tools/ci/review_thread_state.py`` and ``io.flowtree.github.ReviewThread``;
all three are driven by ``tools/ci/testdata/review-thread-cases.json``.

GitHub requests go through ``server`` so the test suite's patches on
``server._github_request`` and ``server._github_graphql_request`` apply.
"""

import hashlib
import json
from typing import Optional

REVIEW_COMMENT_FRAGMENT = """
fragment ReviewComment on PullRequestReviewComment {
  databaseId
  path
  line
  originalLine
  body
  author { login }
  authorAssociation
  createdAt
  replyTo { databaseId }
}
"""
"""The fields every query here reads from one review comment."""

REVIEW_THREADS_QUERY = """
query($owner: String!, $repo: String!, $pr: Int!, $cursor: String, $threadPage: Int!) {
  viewer { login }
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $pr) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes {
          isResolved
          comments(first: 1) {
            totalCount
            nodes { ...ReviewComment }
          }
          latest: comments(last: $threadPage) {
            nodes { ...ReviewComment }
          }
        }
      }
    }
  }
}
""" + REVIEW_COMMENT_FRAGMENT
"""Every review thread of a pull request: its root comment (``comments``,
the first page of one) and its newest comments (``latest``, the last page of
:data:`THREAD_PAGE`). A thread longer than that page is read as its root plus
its newest comments, so neither the root, which carries the thread's state,
nor the latest reply is lost, whatever the thread's length."""

REVIEW_HISTORY_QUERY = """
query($owner: String!, $repo: String!, $pr: Int!, $cursor: String) {
  viewer { login }
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $pr) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes {
          id
          isResolved
          comments(first: 1) {
            totalCount
            pageInfo { hasNextPage endCursor }
            nodes { ...ReviewComment }
          }
          newest: comments(last: 1) {
            nodes { databaseId }
          }
        }
      }
    }
  }
}
""" + REVIEW_COMMENT_FRAGMENT
"""Every review thread of a pull request with its comment count, its root
comment (which orders the threads), the cursor after the root and the id of
its newest comment (``newest``, read only for :func:`listing_version`). Only
the root is read in full here, so the listing costs the same whatever the
threads' lengths; the rest of a thread that overlaps the requested page is
read by :data:`THREAD_COMMENTS_QUERY`, so no comment in its middle is
skipped."""

THREAD_COMMENTS_QUERY = """
query($id: ID!, $cursor: String, $commentPage: Int!) {
  node(id: $id) {
    ... on PullRequestReviewThread {
      comments(first: $commentPage, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes { ...ReviewComment }
      }
    }
  }
}
""" + REVIEW_COMMENT_FRAGMENT
"""The next page of one review thread's comments, in thread order."""

HISTORY_PAGE = 100
"""How many comments of a thread each :data:`THREAD_COMMENTS_QUERY` request
reads."""

HISTORY_DEFAULT_LIMIT = 100
"""Page size of the full history when the caller passes ``limit=0``."""

HISTORY_MAX_LIMIT = 200
"""The largest ``limit`` the full history accepts in one call."""

AGENT_REPLY_MARKER = "<!-- flowtree-agent-reply -->"
"""The hidden HTML comment every agent reply ends with. GitHub renders it as
nothing, so a reader sees only the reply's text."""

TRUSTED_ASSOCIATIONS = frozenset({"OWNER", "MEMBER", "COLLABORATOR"})
"""The GitHub ``authorAssociation`` values of accounts with write access. Only
a marked reply from one of them answers a thread."""

TRAILING_WHITESPACE = " \t\n\r\f\v"
"""The characters that may follow the marker in an answering reply: ASCII
whitespace only, the same set in every implementation of the rule."""

THREAD_PAGE = 50
"""How many of a thread's newest comments the query reads, passed as its
``threadPage`` variable."""

MAX_COMMENTS = 50
"""How many of the newest comments ``fetch_review_comments`` selects; the
roots of their threads are returned beyond this count."""


def _login(node: Optional[dict]) -> Optional[str]:
    """The author login of a GraphQL comment node, or ``None`` for a deleted account."""
    return ((node or {}).get("author") or {}).get("login")


def with_marker(body: str) -> str:
    """``body`` followed by :data:`AGENT_REPLY_MARKER`, unless it already ends
    with it."""
    text = (body or "").rstrip()
    if text.endswith(AGENT_REPLY_MARKER):
        return text
    return f"{text}\n\n{AGENT_REPLY_MARKER}"


def is_answered(comment_bodies: list, latest_association: Optional[str] = None) -> bool:
    """Whether a thread whose comments, in thread order, have these bodies has
    been answered by an agent: it has a reply after its root, its latest
    comment, trailing :data:`TRAILING_WHITESPACE` aside, ends with
    :data:`AGENT_REPLY_MARKER` as :func:`with_marker` writes it, and that
    comment's author has write access. A comment that merely quotes or
    mentions the marker is not an answer, and neither is one an account
    without write access ends with it. A single-comment thread is never
    answered, whoever wrote it.

    Args:
        comment_bodies: The bodies of the thread's comments, root first; a
            long thread may be given as its root and its newest comments.
        latest_association: The latest comment's GitHub ``authorAssociation``;
            only :data:`TRUSTED_ASSOCIATIONS` answer. ``None`` when it was not
            read, which never answers.

    Returns:
        ``True`` when an agent spoke last, ``False`` otherwise.
    """
    if len(comment_bodies) < 2:
        return False
    # TODO(review): github_tools.github_pr_review_comments docstring still omits the write-access rule.
    return (latest_association in TRUSTED_ASSOCIATIONS
            and (comment_bodies[-1] or "").rstrip(TRAILING_WHITESPACE).endswith(AGENT_REPLY_MARKER))


def thread_comments(thread: dict) -> list:
    """Convert one GraphQL review thread into the tool's comment dicts.

    Each comment carries ``in_reply_to_id`` (the ``databaseId`` of the comment
    it replies to, ``None`` for the root) and ``thread_root_id`` (the
    ``databaseId`` of the thread's root, the comment ``github_pr_reply``
    answers). ``thread_root_id`` is taken from the thread's first comment, not
    from following ``in_reply_to_id``, so it is known even when the parent a
    reply names lies in the middle of a long thread that was not read. The
    root comment additionally carries the thread's state:

    - ``thread_comment_count``: comments in the thread, root included.
    - ``thread_last_author``: login of the thread's latest comment.
    - ``thread_answered``: ``True`` when an agent spoke last
      (:func:`is_answered`), ``False`` otherwise. It is never decided by
      ``thread_last_author``: the owner and the agents share one login.

    Args:
        thread: A ``reviewThreads`` node from :data:`REVIEW_THREADS_QUERY`,
            or one whose ``comments`` holds every comment of the thread
            (:func:`fetch_review_history`).

    Returns:
        The comments read: the thread's root followed by its newest comments
        (at most :data:`THREAD_PAGE`), or the whole thread, in thread order,
        each comment once.
    """
    connection = thread.get("comments") or {}
    latest_nodes = (thread.get("latest") or {}).get("nodes") or []
    nodes = []
    seen = set()
    for c in (connection.get("nodes") or []) + latest_nodes:
        if c.get("databaseId") not in seen:
            seen.add(c.get("databaseId"))
            nodes.append(c)
    last_author = _login(nodes[-1] if nodes else None)
    first = (connection.get("nodes") or [None])[0] or {}
    root_id = None if (first.get("replyTo") or {}).get("databaseId") else first.get("databaseId")

    comments = []
    for c in nodes:
        reply_to = (c.get("replyTo") or {}).get("databaseId")
        comment = {
            "id": c.get("databaseId"),
            "path": c.get("path"),
            "line": c.get("line") or c.get("originalLine"),
            "body": c.get("body"),
            "user": _login(c),
            "created_at": c.get("createdAt"),
            "in_reply_to_id": reply_to,
            "thread_root_id": c.get("databaseId") if reply_to is None else root_id,
        }
        if reply_to is None:
            comment["thread_comment_count"] = connection.get("totalCount", len(nodes))
            comment["thread_last_author"] = last_author
            comment["thread_answered"] = (
                connection.get("totalCount", len(nodes)) > 1
                and is_answered([n.get("body") for n in nodes],
                                nodes[-1].get("authorAssociation")))
        comments.append(comment)
    return comments


def fetch_review_comments(owner: str, repo: str, pr_number: int,
                          include_resolved: bool) -> dict:
    """Read the review-thread comments of one pull request.

    Uses GraphQL rather than REST ``/pulls/{pr}/comments``, which pages at 30
    and does not expose a thread's resolution state.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: The PR number.
        include_resolved: Include comments of resolved threads, each with an
            ``is_resolved`` field.

    Returns:
        ``{"ok": True, "comments": [...], "count": n, "agent_login": login,
        "total": t, "truncated": bool, "complete": bool}`` or an error dict.
        ``comments`` is selected by :func:`newest_with_roots` from
        :data:`MAX_COMMENTS`; ``total`` counts every comment of the threads
        considered, and when the selection or a long thread's unread middle
        leaves any out, ``truncated`` is ``True`` and ``omitted`` and
        ``note`` say how many and how to read them
        (:func:`fetch_review_history`).
    """
    threads, agent_login, err = _read_threads(
        REVIEW_THREADS_QUERY,
        {"owner": owner, "repo": repo, "pr": pr_number, "threadPage": THREAD_PAGE})
    if err:
        return err
    all_comments = []
    total = 0
    for thread in threads:
        is_resolved = bool(thread.get("isResolved"))
        if is_resolved and not include_resolved:
            continue
        comments = thread_comments(thread)
        total += (thread.get("comments") or {}).get("totalCount", len(comments))
        for comment in comments:
            if include_resolved:
                comment["is_resolved"] = is_resolved
            all_comments.append(comment)

    top_comments = newest_with_roots(all_comments, MAX_COMMENTS)
    result = {"ok": True, "comments": top_comments, "count": len(top_comments),
              "agent_login": agent_login, "total": total,
              "truncated": total > len(top_comments),
              "complete": total <= len(top_comments)}
    if result["truncated"]:
        result["omitted"] = total - len(top_comments)
        result["note"] = (
            f"Showing {len(top_comments)} of {total} review-thread comments (the "
            f"newest {MAX_COMMENTS} plus their thread roots). Pass "
            "full_history=true with offset/limit to page through every comment.")
    return result


def _read_threads(query: str, variables: dict) -> tuple:
    """Read every review thread of a pull request, following the threads
    connection's pages.

    Args:
        query: :data:`REVIEW_THREADS_QUERY` or :data:`REVIEW_HISTORY_QUERY`.
        variables: The query's variables other than ``cursor``.

    Returns:
        ``(threads, agent_login, None)`` with the ``reviewThreads`` nodes in
        GitHub's order, or ``(None, None, error_dict)``.
    """
    threads = []
    agent_login = None
    cursor = None
    while True:
        data, err = _graphql_data(query, dict(variables, cursor=cursor))
        if err:
            return None, None, err
        agent_login = agent_login or (data.get("viewer") or {}).get("login")
        pr_data = (data.get("repository") or {}).get("pullRequest") or {}
        connection = pr_data.get("reviewThreads") or {}
        threads.extend(connection.get("nodes") or [])
        page_info = connection.get("pageInfo") or {}
        if not page_info.get("hasNextPage"):
            return threads, agent_login, None
        cursor = page_info.get("endCursor")


def _graphql_data(query: str, variables: dict) -> tuple:
    """Run one GraphQL request and return ``(data, None)`` or ``(None, error_dict)``."""
    result = server._github_graphql_request(query, variables)
    if isinstance(result, dict) and "errors" in result:
        return None, {"ok": False,
                      "error": result["errors"][0].get("message", "GraphQL error")}
    if not isinstance(result, dict) or "data" not in result:
        return None, (result if isinstance(result, dict) else {
            "ok": False, "error": "Unexpected response from GitHub GraphQL"})
    return result.get("data") or {}, None


def page_fields(total: int, offset: int, count: int) -> dict:
    """Describe which part of an ordered listing a page holds.

    Args:
        total: How many items the whole listing has.
        offset: Position of the page's first item.
        count: How many items the page holds.

    Returns:
        ``total``, ``offset``, ``next_offset`` (``None`` on the last page),
        ``complete`` (``True`` only when the page is the whole listing) and
        ``truncated`` (its negation). A truncated page also reports
        ``omitted_before`` and ``omitted_after``, the items outside it.
    """
    end = offset + count
    next_offset = end if end < total else None
    complete = offset == 0 and next_offset is None
    fields = {"total": total, "offset": offset, "next_offset": next_offset,
              "complete": complete, "truncated": not complete}
    if not complete:
        fields["omitted_before"] = min(offset, total)
        fields["omitted_after"] = max(total - end, 0)
    return fields


def apply_listing_version(result: dict, expected: str) -> dict:
    """Mark whether the pages read so far hold the whole listing.

    ``complete`` describes one page, and a page has a size limit, so a long
    listing is never ``complete`` on any page. A caller that pages it from
    offset 0, following ``next_offset`` and passing the first page's
    ``listing_version`` on every later page, learns from the last page
    whether it has seen every item: ``listing_complete`` is True when that
    page ends the listing, read no changed thread and was cut from a listing
    with the version passed, so every page was cut from the same listing.
    A page whose listing no longer has the version passed reports
    ``listing_changed`` and a ``note`` to read again from offset 0.

    Args:
        result: One page as a fetch produced it, with :func:`page_fields`
            and ``listing_version``; updated in place.
        expected: The ``listing_version`` the caller's earlier pages carried,
            or several, comma-separated, when one call reads companion pull
            requests; empty on the first page.

    Returns:
        ``result``, with ``listing_complete`` and, when the version passed
        is no longer current, ``listing_changed`` and ``note``.
    """
    if not result.get("ok", True) or "listing_version" not in result:
        return result
    versions = {v.strip() for v in expected.split(",") if v.strip()}
    changed = bool(versions) and result["listing_version"] not in versions
    ends = result.get("next_offset") is None and not result.get("changed_threads")
    result["listing_complete"] = bool(
        result.get("complete") or (versions and not changed and ends))
    if changed:
        note = ("The listing changed since the listing_version passed was read, so "
                "these pages must not be joined; read again from offset 0.")
        result["listing_changed"] = True
        result["note"] = f"{result['note']} {note}" if result.get("note") else note
    return result


def digest(shape) -> str:
    """Short hexadecimal digest of a JSON-serialisable listing shape, used
    as a ``listing_version``."""
    return hashlib.sha256(json.dumps(shape).encode("utf-8")).hexdigest()[:16]


def check_page_request(offset: int, limit: int, max_limit: int) -> Optional[dict]:
    """Validate a caller's ``offset``/``limit``: ``None`` when they are
    usable, otherwise an error dict naming the bad value."""
    if offset < 0:
        return {"ok": False, "error": f"offset must be 0 or more, got {offset}"}
    if limit < 0 or limit > max_limit:
        return {"ok": False,
                "error": f"limit must be between 0 and {max_limit}, got {limit}"}
    return None


def fetch_review_history(owner: str, repo: str, pr_number: int,
                         include_resolved: bool, offset: int, limit: int) -> dict:
    """Read one page of every review-thread comment of a pull request.

    The listing is in a stable order: thread by thread, the thread whose
    root is oldest first, and each thread's comments in thread order. Every
    comment of every thread is in it; the middle of a long thread is read by
    paging the thread's ``comments`` connection
    (:data:`THREAD_COMMENTS_QUERY`). Only the threads that overlap the
    requested page are paged, so a page costs the threads listing plus the
    requests for its own threads.

    Positions come from each thread's ``totalCount`` in the threads listing
    read for this page. Every page reads the live listing again, so a
    comment or thread added, deleted, resolved or unresolved between two
    page requests shifts the positions after it, and following
    ``next_offset`` across that change can skip or repeat comments. Each
    page therefore reports ``listing_version``, a digest of the ordered
    listing (each thread's id, comment count and newest comment's id):
    pages whose versions
    differ were cut from different listings and must not be joined; read
    again from offset 0. Within one page, a thread whose comments no
    longer number its ``totalCount`` when paged (one was deleted or added
    between the two requests) cannot be placed exactly: the page is then
    reported as ``truncated`` and not ``complete``, and ``changed_threads``
    and ``note`` say which threads to re-read, so a short read is never
    passed off as the whole history.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: The PR number.
        include_resolved: Include resolved threads, each comment with an
            ``is_resolved`` field.
        offset: Position of the first comment to return.
        limit: How many comments to return; ``0`` means
            :data:`HISTORY_DEFAULT_LIMIT`.

    Returns:
        ``{"ok": True, "comments": [...], "count": n, "agent_login": login,
        "thread_count": threads, "limit": limit, "listing_version": v}``
        plus :func:`page_fields`, or an error dict.
    """
    limit = limit or HISTORY_DEFAULT_LIMIT
    threads, agent_login, err = _read_threads(
        REVIEW_HISTORY_QUERY, {"owner": owner, "repo": repo, "pr": pr_number})
    if err:
        return err
    kept = [t for t in threads if include_resolved or not t.get("isResolved")]
    kept.sort(key=_thread_age)
    total = sum((t.get("comments") or {}).get("totalCount", 0) for t in kept)
    end = offset + limit
    comments = []
    changed = []
    position = 0
    for thread in kept:
        size = (thread.get("comments") or {}).get("totalCount", 0)
        if position < end and position + size > offset:
            nodes, err = _all_thread_comments(thread)
            if err:
                return err
            if len(nodes) != size:
                changed.append({"thread_id": thread.get("id"),
                                "expected": size, "read": len(nodes)})
            complete_thread = dict(thread, comments={"totalCount": size, "nodes": nodes})
            for index, comment in enumerate(thread_comments(complete_thread)[:size]):
                if offset <= position + index < end:
                    if include_resolved:
                        comment["is_resolved"] = bool(thread.get("isResolved"))
                    comments.append(comment)
        position += size
        if position >= end:
            break
    page = page_fields(total, offset, max(0, min(end, total) - offset))
    result = {"ok": True, "comments": comments, "count": len(comments),
              "agent_login": agent_login, "thread_count": len(kept), "limit": limit,
              "listing_version": listing_version(kept), **page}
    if changed:
        result.update(complete=False, truncated=True, changed_threads=changed,
                      note=f"{len(changed)} review thread(s) changed while this page "
                           "was read, so its comments may be incomplete; read the "
                           "page again.")
    return result


def listing_version(threads: list) -> str:
    """Digest of an ordered thread listing, as positions in it are counted.

    Each thread contributes its id, its comment count and the id of its
    newest comment. Two listings that agree on all three for the same
    threads, in the same order, place every comment at the same position,
    and only those share a version; any change that could shift a position
    changes it. A deletion alone changes a count. A deletion matched by an
    addition in the same thread keeps the count, but a reply is always
    appended to its thread, so the newest comment's id changes instead.

    Args:
        threads: ``reviewThreads`` nodes in listing order, as read by
            :data:`REVIEW_HISTORY_QUERY`.

    Returns:
        A short hexadecimal digest.
    """
    shape = [[t.get("id"), (t.get("comments") or {}).get("totalCount", 0),
              (((t.get("newest") or {}).get("nodes") or [{}])[-1] or {}).get("databaseId")]
             for t in threads]
    return digest(shape)


def _thread_age(thread: dict) -> tuple:
    """Sort key putting the thread whose root comment is oldest first."""
    root = ((thread.get("comments") or {}).get("nodes") or [{}])[0] or {}
    return (root.get("createdAt") or "", root.get("databaseId") or 0)


def _all_thread_comments(thread: dict) -> tuple:
    """Every comment of one thread, in thread order.

    Args:
        thread: A ``reviewThreads`` node from :data:`REVIEW_HISTORY_QUERY`.

    Returns:
        ``(nodes, None)`` or ``(None, error_dict)``.
    """
    connection = thread.get("comments") or {}
    nodes = list(connection.get("nodes") or [])
    page_info = connection.get("pageInfo") or {}
    seen_cursors = set()
    while page_info.get("hasNextPage"):
        if page_info.get("endCursor") in seen_cursors:
            return None, {"ok": False,
                          "error": f"Review thread {thread.get('id')} repeats comment "
                                   f"cursor {page_info.get('endCursor')}"}
        seen_cursors.add(page_info.get("endCursor"))
        data, err = _graphql_data(THREAD_COMMENTS_QUERY, {
            "id": thread.get("id"), "cursor": page_info.get("endCursor"),
            "commentPage": HISTORY_PAGE})
        if err:
            return None, err
        page = ((data.get("node") or {}).get("comments")) or {}
        nodes.extend(page.get("nodes") or [])
        page_info = page.get("pageInfo") or {}
    return nodes, None


def newest_with_roots(comments: list, limit: int) -> list:
    """The newest ``limit`` comments, plus the root of every thread they reach.

    Thread state (``thread_answered`` and the rest) is carried only by a
    thread's root comment, and a root is usually the oldest comment of its
    thread. A plain newest-first cut would keep a fresh reviewer reply while
    dropping its root, hiding that the thread is waiting for an answer. Every
    retained reply therefore brings its root along, so the result can exceed
    ``limit`` by at most the number of threads it covers.

    Roots are found through each comment's ``thread_root_id``, never by
    walking ``in_reply_to_id``: in a long thread only the root and the newest
    comments are read, so the parent a reply names may not be among
    ``comments`` while its root is.

    Args:
        comments: Comment dicts from :func:`thread_comments`, any order.
        limit: How many of the newest comments to select.

    Returns:
        The selected comments and their roots, newest first.
    """
    ordered = sorted(comments, key=lambda c: c.get("created_at") or "", reverse=True)
    selected = ordered[:limit]
    selected_ids = {c.get("id") for c in selected}
    by_id = {c.get("id"): c for c in ordered}
    for comment in list(selected):
        root = by_id.get(comment.get("thread_root_id"))
        if root is not None and root.get("id") not in selected_ids:
            selected.append(root)
            selected_ids.add(root.get("id"))
    selected.sort(key=lambda c: c.get("created_at") or "", reverse=True)
    return selected


def thread_root_id(owner: str, repo: str, comment_id: int) -> tuple:
    """Resolve a review comment to the root comment of its thread.

    GitHub's reply endpoint accepts only a thread's root. A comment that is
    itself a reply names its parent in ``in_reply_to_id``; that parent is
    read in turn until a comment with no parent is reached, so a chain such
    as 3 -> 2 -> 1 resolves to 1, not to 2.

    Args:
        owner: Repository owner.
        repo: Repository name.
        comment_id: Any comment of the thread.

    Returns:
        ``(root_id, None)`` or ``(None, error_dict)`` when a comment of the
        chain cannot be read or the chain loops back on itself.
    """
    current = comment_id
    seen = set()
    while current not in seen:
        seen.add(current)
        comment = server._github_request(
            "GET", f"/repos/{owner}/{repo}/pulls/comments/{current}")
        if not isinstance(comment, dict) or comment.get("ok") is False or not comment.get("id"):
            error = comment.get("error") if isinstance(comment, dict) else None
            return None, {"ok": False,
                          "error": f"Cannot read review comment {current}: "
                                   f"{error or 'unexpected response'}"}
        parent = comment.get("in_reply_to_id")
        if not parent:
            return comment["id"], None
        current = parent
    return None, {"ok": False,
                  "error": f"Review comment {comment_id} has a reply chain that "
                           f"loops at comment {current}"}


def reply_in_thread(owner: str, repo: str, pr_number: int,
                    comment_id: int, body: str) -> dict:
    """Post ``body`` as a reply inside the thread that ``comment_id`` belongs to.

    The reply is created with GitHub's reply endpoint, addressed to the
    thread's root comment, so it is nested in the reviewer's thread rather
    than posted as a new comment at the same line. Its body is ``body``
    followed by :data:`AGENT_REPLY_MARKER`, which is what marks the thread as
    answered.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: The PR number.
        comment_id: Any comment of the thread being answered.
        body: The reply text.

    Returns:
        ``{"ok": True, "id": ..., "in_reply_to_id": root}`` or an error dict,
        including when GitHub answers with a comment that is not in the thread.
    """
    root_id, err = thread_root_id(owner, repo, comment_id)
    if err:
        return err
    result = server._github_request(
        "POST",
        f"/repos/{owner}/{repo}/pulls/{pr_number}/comments/{root_id}/replies",
        {"body": with_marker(body)},
    )
    if not isinstance(result, dict) or not result.get("id"):
        return result
    if result.get("in_reply_to_id") != root_id:
        return {"ok": False, "id": result["id"],
                "error": f"GitHub created comment {result['id']} outside thread "
                         f"{root_id} (in_reply_to_id={result.get('in_reply_to_id')})"}
    return {"ok": True, "id": result["id"], "in_reply_to_id": root_id}


# Bound last: the helpers above need ``server`` only when called, and
# ``server`` loads the tool modules that import this one.
import server  # noqa: E402
