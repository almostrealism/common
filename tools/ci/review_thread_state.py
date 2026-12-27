#!/usr/bin/env python3
"""Which review threads of a pull request are still waiting for an answer.

The CI scripts' one definition of an *unanswered* review thread, used by
``pr-status-labels.py`` (a pull request with an unanswered thread is never
``ci: ready for review``) and ``companion-sync.py`` (a new unanswered thread on
an owning or companion pull request restarts the owning pipeline, so a review
pass addresses it).

A thread is answered only when it has a reply after its root comment and its
latest comment ends with :data:`AGENT_REPLY_MARKER`, the hidden HTML comment the
``github_pr_reply`` tool appends to every reply an agent posts, and was written
by an account with write access to the repository: its ``authorAssociation`` is
one of :data:`TRUSTED_ASSOCIATIONS`. The marker is public, so anyone who can
reply to a thread can type it; the association gives it exactly the authority
of someone who could resolve the thread anyway. The author's login never
decides it: agents post through the owner's account, so a login comparison
would call every comment the owner writes answered the moment it is written. A
resolved thread is never waiting.

The same rule is implemented by ``tools/mcp/manager/review_threads.py`` and
``io.flowtree.github.ReviewThread``; all three are driven by the shared
``testdata/review-thread-cases.json`` (``test_review_thread_state.py``), so
they cannot drift.

The temporary switch ``REVIEW_THREADS_ACCEPT_ANY_REPLY`` (a GitHub Actions
configuration variable the CI workflows pass to their scripts as an environment
variable of the same name) relaxes that rule while agent replies do not carry
the marker yet: when it is exactly ``true`` (:func:`accepts_any_reply`) any
reply after the root comment answers a thread, whoever wrote it and whatever it
ends with. Resolved threads and threads no agent answers (:func:`expects_reply`)
are unaffected, and a single-comment thread is still never answered. Unset,
empty or any other value keeps the marker rule. The switch exists only until
the controller deploy that ships the marker, after which the variable is
deleted.

Each unanswered thread is identified by the link of its latest comment, so a
new comment on a thread that was already waiting counts as new activity, while
the same thread read twice is the same identifier.
"""

AGENT_REPLY_MARKER = "<!-- flowtree-agent-reply -->"

TRUSTED_ASSOCIATIONS = frozenset({"OWNER", "MEMBER", "COLLABORATOR"})
"""The GitHub ``authorAssociation`` values of accounts with write access. Only
a marked reply from one of them answers a thread; any other value, or none,
does not."""

TRAILING_WHITESPACE = " \t\n\r\f\v"
"""The characters that may follow the marker in an answering reply: ASCII
whitespace only, the same set in every implementation of the rule."""

THREADS_QUERY = """
query($owner: String!, $name: String!, $number: Int!, $cursor: String) {
  repository(owner: $owner, name: $name) {
    pullRequest(number: $number) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes {
          isResolved
          comments(first: 1) { totalCount nodes { url path body createdAt author { login } } }
          latest: comments(last: 1) { nodes { url body createdAt authorAssociation } }
        }
      }
    }
  }
}
"""

MAX_PAGES = 20

ACCEPT_ANY_REPLY_VARIABLE = "REVIEW_THREADS_ACCEPT_ANY_REPLY"


def accepts_any_reply(value):
    """Whether ``value``, the setting of :data:`ACCEPT_ANY_REPLY_VARIABLE`
    (None when unset), turns the temporary any-reply rule on: only the exact
    string ``true`` does. Anything else, including ``TRUE`` or `` true``, keeps
    the marker rule, so the switch is never on by accident."""
    return value == "true"


def is_answered(comment_bodies, accept_any_reply=False, latest_association=None):
    """Whether a thread whose comments, root first, have these bodies has been
    answered by an agent: it has a reply after its root, its latest comment,
    trailing :data:`TRAILING_WHITESPACE` aside, ends with
    :data:`AGENT_REPLY_MARKER` as every agent reply does, and
    ``latest_association`` (that comment's ``authorAssociation``, None when it
    was not read) is one of :data:`TRUSTED_ASSOCIATIONS`. A comment that merely
    quotes the marker is not an answer, and neither is one that an account
    without write access ends with it. A single-comment thread never is. With
    ``accept_any_reply`` (the temporary switch, :func:`accepts_any_reply`) any
    reply after the root answers it."""
    if len(comment_bodies) < 2:
        return False
    if accept_any_reply:
        return True
    return (latest_association in TRUSTED_ASSOCIATIONS
            and (comment_bodies[-1] or "").rstrip(TRAILING_WHITESPACE).endswith(AGENT_REPLY_MARKER))


def expects_reply(author):
    """Whether a thread whose root comment was written by ``author`` (a login,
    or None for a deleted account) is one an agent is expected to answer.
    CodeRabbit's are not: it re-reviews on every comment, so agents are told
    never to reply to it, and its threads' only remedy is in the code. Mirrors
    ``io.flowtree.github.ReviewThread.expectsReply()``."""
    return "coderabbit" not in (author or "").lower()


def read_thread(node):
    """``(resolved, count, root, latest)`` for one ``reviewThreads`` node, or
    None when the node does not carry everything the thread's state depends
    on: a boolean ``isResolved``, its comments as a list whose first entry is
    an object with a link (:func:`has_link`) whenever the thread has a comment,
    and the latest comment, with its link, whenever it has a reply. Such a node
    cannot be identified, or told apart from an answered
    or resolved thread, so it is never guessed at; in particular a reply-bearing
    thread whose latest comment is missing is not read as its root. An absent
    ``totalCount`` is taken as the number of comment nodes read. Mirrors
    ``io.flowtree.github.ReviewThread.from()``."""
    if not isinstance(node, dict) or not isinstance(node.get("isResolved"), bool):
        return None
    comments = node.get("comments")
    nodes = comments.get("nodes") if isinstance(comments, dict) else None
    if not isinstance(nodes, list):
        return None
    count = comments.get("totalCount", len(nodes))
    if isinstance(count, bool) or not isinstance(count, int) or count < 0:
        return None
    if count == 0:
        return node["isResolved"], 0, {}, {}
    root = nodes[0] if nodes else None
    if not has_link(root):
        return None
    latest_connection = node.get("latest")
    latest_nodes = latest_connection.get("nodes") if isinstance(latest_connection, dict) else None
    latest = latest_nodes[0] if isinstance(latest_nodes, list) and latest_nodes else None
    if count > 1 and not has_link(latest):
        return None
    return node["isResolved"], count, root, latest if isinstance(latest, dict) else root


def has_link(comment):
    """Whether ``comment`` is a comment object with a non-blank string
    ``url``. A thread is identified by its root comment's link and its
    activity by its latest comment's, so a comment without one would let the
    thread drop out of both silently. Mirrors
    ``io.flowtree.github.ReviewThread.hasLink()``."""
    return (isinstance(comment, dict) and isinstance(comment.get("url"), str)
            and bool(comment["url"].strip()))


def unanswered(nodes, accept_any_reply=False):
    """The unanswered, unresolved threads among GraphQL ``reviewThreads``
    nodes, each as ``{"url", "path", "latest_url", "latest_at"}``: the root
    comment's link and file, and the link and time of the thread's latest
    comment (its identifier), or None when any node is unreadable
    (:func:`read_thread`), so a partial read never looks like valid feedback.
    A thread opened by an account no agent answers (:func:`expects_reply`) is
    never waiting, so it can neither hold a pull request out of
    ``ci: ready for review`` nor restart a pipeline. ``accept_any_reply`` is
    passed to :func:`is_answered`."""
    waiting = []
    for node in nodes:
        thread = read_thread(node)
        if thread is None:
            return None
        resolved, count, root, latest = thread
        if resolved or count == 0:
            continue
        if not expects_reply((root.get("author") or {}).get("login")):
            continue
        bodies = [root.get("body")] if count < 2 else [root.get("body"), latest.get("body")]
        if is_answered(bodies, accept_any_reply, latest.get("authorAssociation")):
            continue
        waiting.append({"url": root.get("url"), "path": root.get("path"),
                        "latest_url": latest.get("url") or root.get("url"),
                        "latest_at": latest.get("createdAt") or root.get("createdAt")})
    return waiting


def read_unanswered(graphql, ownerrepo, number, accept_any_reply=False):
    """Every unanswered thread of pull request ``number`` of ``owner/name``,
    following the connection's pages, or None when they cannot all be read —
    a failed or partial read is never mistaken for "nothing waiting".

    ``graphql(query, variables)`` posts one query and returns the parsed
    answer (a dict), so callers inject their own client. ``accept_any_reply``
    is passed to :func:`is_answered`."""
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
            return unanswered(nodes, accept_any_reply)
        if page.get("hasNextPage") is not True or not page.get("endCursor"):
            return None
        cursor = page["endCursor"]
    return None


def describe(threads, limit=3):
    """A short reason naming how many threads wait and the first few links."""
    links = " ".join(thread["url"] for thread in threads[:limit] if thread.get("url"))
    more = " ..." if len(threads) > limit else ""
    return "%d unanswered review thread(s): %s%s" % (len(threads), links, more)
