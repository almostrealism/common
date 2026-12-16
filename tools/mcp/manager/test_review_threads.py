"""Tests for review-thread replies and thread state.

``github_pr_reply`` must answer inside the reviewer's thread: the request that
leaves ar-manager is a POST to GitHub's reply endpoint for the thread's root
comment, with a body of only the reply text. ``github_pr_review_comments``
must report which comment each reply answers and whether each thread's latest
comment is from the agent account.
"""

import json
import os
import sys
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlparse

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import github_api  # noqa: E402


class _ProxyResponse:
    """A controller proxy response wrapping one GitHub answer."""

    def __init__(self, status: int, body):
        self._payload = json.dumps({"status": status, "body": body}).encode("utf-8")

    def read(self):
        return self._payload

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _RecordingProxy:
    """Stands in for ``urlopen``: records each request ar-manager sends to the
    controller proxy and answers from a table keyed by method and GitHub path."""

    def __init__(self, answers: dict):
        self.answers = answers
        self.requests = []

    def __call__(self, req, timeout=None):
        query = parse_qs(urlparse(req.full_url).query)
        path = query["url"][0]
        body = json.loads(req.data.decode("utf-8")) if req.data else None
        self.requests.append((req.get_method(), path, body))
        status, answer = self.answers[(req.get_method(), path)]
        return _ProxyResponse(status, answer)


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
@patch.object(github_api, "_controller_url", "http://controller.test")
class TestGithubPrReplyRequest(unittest.TestCase):
    """The exact requests ``github_pr_reply`` sends through the proxy."""

    def setUp(self):
        _grant_all_scopes()

    def test_reply_to_root_posts_body_only_to_reply_endpoint(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/100"):
                (200, {"id": 100, "in_reply_to_id": None}),
            ("POST", "/repos/owner/repo/pulls/7/comments/100/replies"):
                (201, {"id": 200, "in_reply_to_id": 100}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=100, body="Fixed.", pr_number=7)

        self.assertEqual({"ok": True, "id": 200, "in_reply_to_id": 100}, result)
        self.assertEqual(
            ("POST", "/repos/owner/repo/pulls/7/comments/100/replies", {"body": "Fixed."}),
            proxy.requests[-1])
        self.assertEqual(
            [r for r in proxy.requests if r[0] == "POST"], [proxy.requests[-1]],
            "exactly one write, and it is the thread reply")

    def test_reply_to_a_reply_is_addressed_to_the_thread_root(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/150"):
                (200, {"id": 150, "in_reply_to_id": 100}),
            ("POST", "/repos/owner/repo/pulls/7/comments/100/replies"):
                (201, {"id": 201, "in_reply_to_id": 100}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=150, body="Done.", pr_number=7)

        self.assertTrue(result["ok"], msg=result)
        self.assertEqual(100, result["in_reply_to_id"])
        self.assertEqual(
            [("GET", "/repos/owner/repo/pulls/comments/150", None),
             ("POST", "/repos/owner/repo/pulls/7/comments/100/replies", {"body": "Done."})],
            proxy.requests)

    def test_unreadable_comment_posts_nothing(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/9"): (404, {"message": "Not Found"}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=9, body="x", pr_number=7)

        self.assertFalse(result["ok"])
        self.assertIn("9", result["error"])
        self.assertEqual(["GET"], [r[0] for r in proxy.requests])

    def test_unthreaded_result_is_reported_as_failure(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/100"):
                (200, {"id": 100, "in_reply_to_id": None}),
            ("POST", "/repos/owner/repo/pulls/7/comments/100/replies"):
                (201, {"id": 300, "in_reply_to_id": None}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=100, body="x", pr_number=7)

        self.assertFalse(result["ok"])
        self.assertEqual(300, result["id"])


def _node(comment_id, user, created, reply_to=None):
    """A GraphQL review-thread comment node."""
    return {
        "databaseId": comment_id, "path": "A.java", "line": 10, "originalLine": 10,
        "body": f"comment {comment_id}", "author": {"login": user},
        "createdAt": created,
        "replyTo": {"databaseId": reply_to} if reply_to else None,
    }


def _thread(resolved, nodes):
    """A GraphQL review thread whose latest comment is its last node."""
    return {
        "isResolved": resolved,
        "comments": {"totalCount": len(nodes), "nodes": nodes},
        "latest": {"nodes": nodes[-1:]},
    }


def _response(threads, viewer="agent-account"):
    """A complete GraphQL answer for one page of review threads."""
    return {"data": {
        "viewer": {"login": viewer},
        "repository": {"pullRequest": {"reviewThreads": {
            "pageInfo": {"hasNextPage": False, "endCursor": None},
            "nodes": threads,
        }}},
    }}


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
class TestReviewThreadState(unittest.TestCase):
    """``github_pr_review_comments`` keeps ``in_reply_to_id`` and thread state."""

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_github_graphql_request")
    def test_in_reply_to_id_and_answered_state(self, mock_gql, *_):
        answered = _thread(False, [
            _node(100, "reviewer", "2026-01-01T00:00:00Z"),
            _node(101, "agent-account", "2026-01-02T00:00:00Z", reply_to=100),
        ])
        unanswered = _thread(False, [
            _node(200, "reviewer", "2026-01-01T00:00:00Z"),
            _node(201, "agent-account", "2026-01-02T00:00:00Z", reply_to=200),
            _node(202, "reviewer", "2026-01-03T00:00:00Z", reply_to=200),
        ])
        mock_gql.return_value = _response([answered, unanswered])

        result = server.github_pr_review_comments(pr_number=7)

        self.assertTrue(result["ok"], msg=result)
        self.assertEqual("agent-account", result["agent_login"])
        by_id = {c["id"]: c for c in result["comments"]}
        self.assertIsNone(by_id[100]["in_reply_to_id"])
        self.assertEqual(100, by_id[101]["in_reply_to_id"])
        self.assertEqual(200, by_id[202]["in_reply_to_id"])

        self.assertTrue(by_id[100]["thread_answered"])
        self.assertEqual("agent-account", by_id[100]["thread_last_author"])
        self.assertEqual(2, by_id[100]["thread_comment_count"])
        self.assertFalse(by_id[200]["thread_answered"])
        self.assertEqual("reviewer", by_id[200]["thread_last_author"])
        self.assertEqual(3, by_id[200]["thread_comment_count"])
        self.assertNotIn("thread_answered", by_id[101])

    @patch.object(server, "_github_graphql_request")
    def test_latest_comment_beyond_first_page_decides_state(self, mock_gql, *_):
        thread = _thread(False, [
            _node(100, "reviewer", "2026-01-01T00:00:00Z"),
            _node(101, "agent-account", "2026-01-02T00:00:00Z", reply_to=100),
        ])
        thread["latest"] = {"nodes": [_node(160, "reviewer", "2026-02-01T00:00:00Z",
                                            reply_to=100)]}
        thread["comments"]["totalCount"] = 60
        mock_gql.return_value = _response([thread])

        result = server.github_pr_review_comments(pr_number=7)

        root = next(c for c in result["comments"] if c["id"] == 100)
        self.assertFalse(root["thread_answered"])
        self.assertEqual(60, root["thread_comment_count"])

    @patch.object(server, "_github_graphql_request")
    def test_query_asks_for_reply_target_and_viewer(self, mock_gql, *_):
        mock_gql.return_value = _response([])
        server.github_pr_review_comments(pr_number=7)
        query = mock_gql.call_args[0][0]
        self.assertIn("replyTo { databaseId }", query)
        self.assertIn("viewer { login }", query)


if __name__ == "__main__":
    unittest.main()
