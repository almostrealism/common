"""Pull-request review threads: reading them and replying inside them.

A review thread is a root comment anchored to a path and line plus the
replies GitHub nests under it. Two tools depend on that structure:

- ``github_pr_review_comments`` reads every thread and reports, for each
  comment, the comment it replies to (``in_reply_to_id``), and for each root
  comment whether the thread has been answered by an agent.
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
marker (:func:`is_answered`). The same rule is implemented by
``tools/ci/review_thread_state.py`` and ``io.flowtree.github.ReviewThread``;
all three are driven by ``tools/ci/testdata/review-thread-cases.json``.

GitHub requests go through ``server`` so the test suite's patches on
``server._github_request`` and ``server._github_graphql_request`` apply.
"""

from typing import Optional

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

fragment ReviewComment on PullRequestReviewComment {
  databaseId
  path
  line
  originalLine
  body
  author { login }
  createdAt
  replyTo { databaseId }
}
"""
"""Every review thread of a pull request: its root comment (``comments``,
the first page of one) and its newest comments (``latest``, the last page of
:data:`THREAD_PAGE`). A thread longer than that page is read as its root plus
its newest comments, so neither the root, which carries the thread's state,
nor the latest reply is lost, whatever the thread's length."""

AGENT_REPLY_MARKER = "<!-- flowtree-agent-reply -->"
"""The hidden HTML comment every agent reply ends with. GitHub renders it as
nothing, so a reader sees only the reply's text."""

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


def is_answered(comment_bodies: list) -> bool:
    """Whether a thread whose comments, in thread order, have these bodies has
    been answered by an agent: it has a reply after its root, and its latest
    comment, trailing whitespace aside, ends with :data:`AGENT_REPLY_MARKER`
    as :func:`with_marker` writes it. A comment that merely quotes or mentions
    the marker is not an answer. A single-comment thread is never answered,
    whoever wrote it.

    Args:
        comment_bodies: The bodies of the thread's comments, root first; a
            long thread may be given as its root and its newest comments.

    Returns:
        ``True`` when an agent spoke last, ``False`` otherwise.
    """
    if len(comment_bodies) < 2:
        return False
    return (comment_bodies[-1] or "").rstrip().endswith(AGENT_REPLY_MARKER)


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
        thread: A ``reviewThreads`` node from :data:`REVIEW_THREADS_QUERY`.

    Returns:
        The thread's root followed by its newest comments (at most
        :data:`THREAD_PAGE`), in thread order, each comment once.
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
                and is_answered([n.get("body") for n in nodes]))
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
        ``{"ok": True, "comments": [...], "count": n, "agent_login": login}``
        (selected by :func:`newest_with_roots` from :data:`MAX_COMMENTS`)
        or an error dict.
    """
    all_comments = []
    agent_login = None
    cursor = None
    while True:
        variables = {"owner": owner, "repo": repo, "pr": pr_number, "cursor": cursor,
                     "threadPage": THREAD_PAGE}
        result = server._github_graphql_request(REVIEW_THREADS_QUERY, variables)

        if isinstance(result, dict) and "errors" in result:
            return {"ok": False,
                    "error": result["errors"][0].get("message", "GraphQL error")}
        if not isinstance(result, dict) or "data" not in result:
            return result if isinstance(result, dict) else {
                "ok": False, "error": "Unexpected response from GitHub GraphQL"}

        data = result.get("data") or {}
        agent_login = agent_login or (data.get("viewer") or {}).get("login")
        pr_data = (data.get("repository") or {}).get("pullRequest") or {}
        threads_connection = pr_data.get("reviewThreads") or {}

        for thread in threads_connection.get("nodes") or []:
            is_resolved = bool(thread.get("isResolved"))
            if is_resolved and not include_resolved:
                continue
            for comment in thread_comments(thread):
                if include_resolved:
                    comment["is_resolved"] = is_resolved
                all_comments.append(comment)

        page_info = threads_connection.get("pageInfo") or {}
        if not page_info.get("hasNextPage"):
            break
        cursor = page_info.get("endCursor")

    top_comments = newest_with_roots(all_comments, MAX_COMMENTS)
    return {"ok": True, "comments": top_comments, "count": len(top_comments),
            "agent_login": agent_login}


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
