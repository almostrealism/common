#!/usr/bin/env python3
"""Which review threads of a pull request are still waiting for an answer.

The CI scripts' one definition of an *unanswered* review thread, used by
``pr-status-labels.py`` (a pull request with an unanswered thread is never
``ci: ready for review``) and ``companion-sync.py`` (a new unanswered thread on
an owning or companion pull request restarts the owning pipeline, so a review
pass addresses it).

A thread is answered only when it has a reply after its root comment and its
latest comment carries :data:`AGENT_REPLY_MARKER`, the hidden HTML comment the
``github_pr_reply`` tool appends to every reply an agent posts. The author's
login never decides it: agents post through the owner's account, so a login
comparison would call every comment the owner writes answered the moment it is
written. A resolved thread is never waiting.

The same rule is implemented by ``tools/mcp/manager/review_threads.py`` and
``io.flowtree.github.ReviewThread``; all three are driven by the shared
``testdata/review-thread-cases.json`` (``test_review_thread_state.py``), so
they cannot drift.

Each unanswered thread is identified by the link of its latest comment, so a
new comment on a thread that was already waiting counts as new activity, while
the same thread read twice is the same identifier.
"""

AGENT_REPLY_MARKER = "<!-- flowtree-agent-reply -->"

THREADS_QUERY = """
query($owner: String!, $name: String!, $number: Int!, $cursor: String) {
  repository(owner: $owner, name: $name) {
    pullRequest(number: $number) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes {
          isResolved
          comments(first: 1) { totalCount nodes { url path body createdAt author { login } } }
          latest: comments(last: 1) { nodes { url body createdAt } }
        }
      }
    }
  }
}
"""

MAX_PAGES = 20


def is_answered(comment_bodies):
    """Whether a thread whose comments, root first, have these bodies has been
    answered by an agent: it has a reply after its root and its latest comment
    carries :data:`AGENT_REPLY_MARKER`. A single-comment thread never is."""
    if len(comment_bodies) < 2:
        return False
    return AGENT_REPLY_MARKER in (comment_bodies[-1] or "")


def expects_reply(author):
    """Whether a thread whose root comment was written by ``author`` (a login,
    or None for a deleted account) is one an agent is expected to answer.
    CodeRabbit's are not: it re-reviews on every comment, so agents are told
    never to reply to it, and its threads' only remedy is in the code. Mirrors
    ``io.flowtree.github.ReviewThread.expectsReply()``."""
    return "coderabbit" not in (author or "").lower()


def unanswered(nodes):
    """The unanswered, unresolved threads among GraphQL ``reviewThreads``
    nodes, each as ``{"url", "path", "latest_url", "latest_at"}``: the root
    comment's link and file, and the link and time of the thread's latest
    comment (its identifier). A thread opened by an account no agent answers
    (:func:`expects_reply`) is never waiting, so it can neither hold a pull
    request out of ``ci: ready for review`` nor restart a pipeline."""
    waiting = []
    for node in nodes:
        if node.get("isResolved"):
            continue
        comments = node.get("comments") or {}
        root = ((comments.get("nodes") or [None])[0]) or {}
        latest = (((node.get("latest") or {}).get("nodes") or [None])[0]) or root
        count = comments.get("totalCount") or 0
        if count == 0:
            continue
        if not expects_reply((root.get("author") or {}).get("login")):
            continue
        bodies = [root.get("body")] if count < 2 else [root.get("body"), latest.get("body")]
        if is_answered(bodies):
            continue
        waiting.append({"url": root.get("url"), "path": root.get("path"),
                        "latest_url": latest.get("url") or root.get("url"),
                        "latest_at": latest.get("createdAt") or root.get("createdAt")})
    return waiting


def read_unanswered(graphql, ownerrepo, number):
    """Every unanswered thread of pull request ``number`` of ``owner/name``,
    following the connection's pages, or None when they cannot all be read —
    a failed or partial read is never mistaken for "nothing waiting".

    ``graphql(query, variables)`` posts one query and returns the parsed
    answer (a dict), so callers inject their own client."""
    owner, _, name = ownerrepo.partition("/")
    nodes = []
    cursor = None
    for _ in range(MAX_PAGES):
        answer = graphql(THREADS_QUERY, {"owner": owner, "name": name,
                                         "number": number, "cursor": cursor})
        if not isinstance(answer, dict) or answer.get("errors"):
            return None
        threads = ((((answer.get("data") or {}).get("repository") or {})
                    .get("pullRequest") or {}).get("reviewThreads"))
        if not isinstance(threads, dict) or not isinstance(threads.get("nodes"), list):
            return None
        nodes.extend(threads["nodes"])
        page = threads.get("pageInfo") or {}
        if page.get("hasNextPage") is False:
            return unanswered(nodes)
        if page.get("hasNextPage") is not True or not page.get("endCursor"):
            return None
        cursor = page["endCursor"]
    return None


def describe(threads, limit=3):
    """A short reason naming how many threads wait and the first few links."""
    links = " ".join(thread["url"] for thread in threads[:limit] if thread.get("url"))
    more = " ..." if len(threads) > limit else ""
    return "%d unanswered review thread(s): %s%s" % (len(threads), links, more)
