"""Pull-request review threads: reading them and replying inside them.

A review thread is a root comment anchored to a path and line plus the
replies GitHub nests under it. Two tools depend on that structure:

- ``github_pr_review_comments`` reads every thread and reports, for each
  comment, the comment it replies to (``in_reply_to_id``), and for each root
  comment whether the thread has been answered by the agent account.
- ``github_pr_reply`` answers a thread. GitHub's reply endpoint
  (``POST /pulls/{n}/comments/{comment_id}/replies``) accepts only a thread's
  root comment, so a reply to a reply is first resolved to its root.

The "agent account" is the account the controller's GitHub token
authenticates as (GraphQL ``viewer``): every reply ar-manager posts is made
through that token, so a thread whose latest comment is by that account has
been answered, and one whose latest comment is by anyone else is waiting for
an answer.

GitHub requests go through ``server`` so the test suite's patches on
``server._github_request`` and ``server._github_graphql_request`` apply.
"""

from typing import Optional

REVIEW_THREADS_QUERY = """
query($owner: String!, $repo: String!, $pr: Int!, $cursor: String) {
  viewer { login }
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $pr) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes {
          isResolved
          comments(first: 50) {
            totalCount
            nodes {
              databaseId
              path
              line
              originalLine
              body
              author { login }
              createdAt
              replyTo { databaseId }
            }
          }
          latest: comments(last: 1) {
            nodes { author { login } }
          }
        }
      }
    }
  }
}
"""
"""Every review thread of a pull request, with each comment's ``replyTo`` and
each thread's latest comment. ``latest`` is read separately so a thread longer
than the first page of comments still reports who spoke last."""

MAX_COMMENTS = 50
"""The most comments ``fetch_review_comments`` returns, newest first."""


def _login(node: Optional[dict]) -> Optional[str]:
    """The author login of a GraphQL comment node, or ``None`` for a deleted account."""
    return ((node or {}).get("author") or {}).get("login")


def thread_comments(thread: dict, agent_login: Optional[str]) -> list:
    """Convert one GraphQL review thread into the tool's comment dicts.

    Each comment carries ``in_reply_to_id`` (the ``databaseId`` of the comment
    it replies to, ``None`` for the root). The root comment additionally
    carries the thread's state:

    - ``thread_comment_count``: comments in the thread, root included.
    - ``thread_last_author``: login of the thread's latest comment.
    - ``thread_answered``: ``True`` when that latest comment is by the agent
      account, ``False`` when it is by anyone else, ``None`` when the agent
      account is unknown.

    Args:
        thread: A ``reviewThreads`` node from :data:`REVIEW_THREADS_QUERY`.
        agent_login: The agent account's login, or ``None`` when unknown.

    Returns:
        The thread's comments in thread order.
    """
    connection = thread.get("comments") or {}
    nodes = connection.get("nodes") or []
    latest_nodes = (thread.get("latest") or {}).get("nodes") or []
    last_author = _login(latest_nodes[-1] if latest_nodes else (nodes[-1] if nodes else None))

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
        }
        if reply_to is None:
            comment["thread_comment_count"] = connection.get("totalCount", len(nodes))
            comment["thread_last_author"] = last_author
            comment["thread_answered"] = (
                None if not agent_login else last_author == agent_login)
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
        (newest first, at most :data:`MAX_COMMENTS`) or an error dict.
    """
    all_comments = []
    agent_login = None
    cursor = None
    while True:
        variables = {"owner": owner, "repo": repo, "pr": pr_number, "cursor": cursor}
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
            for comment in thread_comments(thread, agent_login):
                if include_resolved:
                    comment["is_resolved"] = is_resolved
                all_comments.append(comment)

        page_info = threads_connection.get("pageInfo") or {}
        if not page_info.get("hasNextPage"):
            break
        cursor = page_info.get("endCursor")

    all_comments.sort(key=lambda c: c.get("created_at") or "", reverse=True)
    # TODO(review): the newest-50 cut can drop an old root, losing thread_answered for a thread with a fresh reviewer reply.
    top_comments = all_comments[:MAX_COMMENTS]
    return {"ok": True, "comments": top_comments, "count": len(top_comments),
            "agent_login": agent_login}


def thread_root_id(owner: str, repo: str, comment_id: int) -> tuple:
    """Resolve a review comment to the root comment of its thread.

    GitHub's reply endpoint accepts only a thread's root; a comment that is
    itself a reply names its root in ``in_reply_to_id``.

    Args:
        owner: Repository owner.
        repo: Repository name.
        comment_id: Any comment of the thread.

    Returns:
        ``(root_id, None)`` or ``(None, error_dict)`` when the comment cannot
        be read.
    """
    comment = server._github_request(
        "GET", f"/repos/{owner}/{repo}/pulls/comments/{comment_id}")
    if not isinstance(comment, dict) or comment.get("ok") is False or not comment.get("id"):
        error = comment.get("error") if isinstance(comment, dict) else None
        return None, {"ok": False,
                      "error": f"Cannot read review comment {comment_id}: "
                               f"{error or 'unexpected response'}"}
    return comment.get("in_reply_to_id") or comment["id"], None


def reply_in_thread(owner: str, repo: str, pr_number: int,
                    comment_id: int, body: str) -> dict:
    """Post ``body`` as a reply inside the thread that ``comment_id`` belongs to.

    The reply is created with GitHub's reply endpoint and a body of only
    ``body``, addressed to the thread's root comment, so it is nested in the
    reviewer's thread rather than posted as a new comment at the same line.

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
        {"body": body},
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
