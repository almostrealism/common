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
import companion_prs  # noqa: E402
import review_threads  # noqa: E402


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
            ("POST", "/repos/owner/repo/pulls/7/comments/100/replies", {"body": "Fixed.\n\n" + review_threads.AGENT_REPLY_MARKER}),
            proxy.requests[-1])
        self.assertEqual(
            [r for r in proxy.requests if r[0] == "POST"], [proxy.requests[-1]],
            "exactly one write, and it is the thread reply")

    def test_reply_to_a_reply_is_addressed_to_the_thread_root(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/150"):
                (200, {"id": 150, "in_reply_to_id": 100}),
            ("GET", "/repos/owner/repo/pulls/comments/100"):
                (200, {"id": 100, "in_reply_to_id": None}),
            ("POST", "/repos/owner/repo/pulls/7/comments/100/replies"):
                (201, {"id": 201, "in_reply_to_id": 100}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=150, body="Done.", pr_number=7)

        self.assertTrue(result["ok"], msg=result)
        self.assertEqual(100, result["in_reply_to_id"])
        self.assertEqual(
            [("GET", "/repos/owner/repo/pulls/comments/150", None),
             ("GET", "/repos/owner/repo/pulls/comments/100", None),
             ("POST", "/repos/owner/repo/pulls/7/comments/100/replies", {"body": "Done.\n\n" + review_threads.AGENT_REPLY_MARKER})],
            proxy.requests)

    def test_reply_chain_is_followed_to_its_root(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/3"): (200, {"id": 3, "in_reply_to_id": 2}),
            ("GET", "/repos/owner/repo/pulls/comments/2"): (200, {"id": 2, "in_reply_to_id": 1}),
            ("GET", "/repos/owner/repo/pulls/comments/1"): (200, {"id": 1, "in_reply_to_id": None}),
            ("POST", "/repos/owner/repo/pulls/7/comments/1/replies"):
                (201, {"id": 4, "in_reply_to_id": 1}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=3, body="Done.", pr_number=7)

        self.assertEqual({"ok": True, "id": 4, "in_reply_to_id": 1}, result)
        self.assertEqual(
            [r[1] for r in proxy.requests if r[0] == "POST"],
            ["/repos/owner/repo/pulls/7/comments/1/replies"])

    def test_looping_reply_chain_posts_nothing(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/3"): (200, {"id": 3, "in_reply_to_id": 2}),
            ("GET", "/repos/owner/repo/pulls/comments/2"): (200, {"id": 2, "in_reply_to_id": 3}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=3, body="x", pr_number=7)

        self.assertFalse(result["ok"])
        self.assertIn("loops", result["error"])
        self.assertEqual(["GET", "GET"], [r[0] for r in proxy.requests])

    def test_unreadable_parent_posts_nothing(self, *_):
        proxy = _RecordingProxy({
            ("GET", "/repos/owner/repo/pulls/comments/3"): (200, {"id": 3, "in_reply_to_id": 2}),
            ("GET", "/repos/owner/repo/pulls/comments/2"): (404, {"message": "Not Found"}),
        })
        with patch.object(github_api, "urlopen", proxy):
            result = server.github_pr_reply(comment_id=3, body="x", pr_number=7)

        self.assertFalse(result["ok"])
        self.assertIn("comment 2", result["error"])
        self.assertNotIn("POST", [r[0] for r in proxy.requests])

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
    """A GraphQL review-thread comment node. A comment by ``agent-account``
    is an agent reply, so it ends with the marker ``github_pr_reply`` adds."""
    body = f"comment {comment_id}"
    if user == "agent-account":
        body = review_threads.with_marker(body)
    return {
        "databaseId": comment_id, "path": "A.java", "line": 10, "originalLine": 10,
        "body": body, "author": {"login": user},
        "authorAssociation": "OWNER" if user in ("owner", "agent-account") else "NONE",
        "createdAt": created,
        "replyTo": {"databaseId": reply_to} if reply_to else None,
    }


def _thread(resolved, nodes):
    """A GraphQL review thread as the query reads it: its root (``comments``,
    first page of one) and its newest ``THREAD_PAGE`` comments (``latest``)."""
    return {
        "isResolved": resolved,
        "comments": {"totalCount": len(nodes), "nodes": nodes[:1]},
        "latest": {"nodes": nodes[-review_threads.THREAD_PAGE:]},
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
    def test_long_thread_returns_root_and_newest_comments(self, mock_gql, *_):
        page = review_threads.THREAD_PAGE
        nodes = [_node(100, "reviewer", "2026-01-01T00:00:00Z")]
        nodes += [_node(100 + i, "agent-account" if i % 2 else "reviewer",
                        f"2026-02-01T00:{i // 60:02d}:{i % 60:02d}Z", reply_to=100)
                  for i in range(1, page + 11)]
        nodes.append(_node(999, "reviewer", "2026-03-01T00:00:00Z", reply_to=100))
        mock_gql.return_value = _response([_thread(False, nodes)])

        result = server.github_pr_review_comments(pr_number=7)

        ids = [c["id"] for c in result["comments"]]
        self.assertEqual(999, ids[0], "the newest reply beyond the first 50 is returned")
        self.assertIn(100, ids, "the root is returned with it")
        self.assertNotIn(101, ids, "the middle of the thread is not")
        self.assertEqual(len(set(ids)), len(ids))
        self.assertEqual(review_threads.MAX_COMMENTS + 1, result["count"])
        root = next(c for c in result["comments"] if c["id"] == 100)
        self.assertFalse(root["thread_answered"])
        self.assertEqual("reviewer", root["thread_last_author"])
        self.assertEqual(len(nodes), root["thread_comment_count"])

    @patch.object(server, "_github_graphql_request")
    def test_long_thread_reply_to_unread_middle_comment_keeps_root(self, mock_gql, *_):
        page = review_threads.THREAD_PAGE
        nodes = [_node(100, "reviewer", "2026-01-01T00:00:00Z")]
        nodes += [_node(100 + i, "agent-account" if i % 2 else "reviewer",
                        f"2026-02-01T00:{i // 60:02d}:{i % 60:02d}Z", reply_to=100)
                  for i in range(1, page + 11)]
        nodes.append(_node(999, "reviewer", "2026-03-01T00:00:00Z", reply_to=101))
        busy = [_thread(False, [_node(5000 + i, "reviewer", f"2026-02-15T{i % 24:02d}:{i // 24:02d}:00Z")])
                for i in range(review_threads.MAX_COMMENTS)]
        mock_gql.return_value = _response(busy + [_thread(False, nodes)])

        result = server.github_pr_review_comments(pr_number=7)

        by_id = {c["id"]: c for c in result["comments"]}
        self.assertEqual(999, result["comments"][0]["id"])
        self.assertEqual(101, by_id[999]["in_reply_to_id"])
        self.assertNotIn(101, by_id, "the parent lies outside the newest page")
        self.assertEqual(100, by_id[999]["thread_root_id"])
        self.assertIn(100, by_id, "the root comes back with the reply")
        self.assertFalse(by_id[100]["thread_answered"])
        self.assertEqual(100, by_id[100]["thread_root_id"])

    @patch.object(server, "_github_graphql_request")
    def test_short_thread_is_not_duplicated(self, mock_gql, *_):
        thread = _thread(False, [
            _node(100, "reviewer", "2026-01-01T00:00:00Z"),
            _node(101, "agent-account", "2026-01-02T00:00:00Z", reply_to=100),
        ])
        self.assertEqual(100, thread["latest"]["nodes"][0]["databaseId"])
        mock_gql.return_value = _response([thread])

        result = server.github_pr_review_comments(pr_number=7)

        self.assertEqual([101, 100], [c["id"] for c in result["comments"]])
        self.assertTrue(result["comments"][1]["thread_answered"])

    @patch.object(server, "_github_graphql_request")
    def test_query_asks_for_reply_target_and_viewer(self, mock_gql, *_):
        mock_gql.return_value = _response([])
        server.github_pr_review_comments(pr_number=7)
        query = mock_gql.call_args[0][0]
        self.assertIn("replyTo { databaseId }", query)
        self.assertIn("viewer { login }", query)
        self.assertIn("comments(first: 1)", query)
        self.assertIn("latest: comments(last: $threadPage)", query)
        self.assertEqual(review_threads.THREAD_PAGE, mock_gql.call_args[0][1]["threadPage"])

    @patch.object(server, "_github_graphql_request")
    def test_cut_keeps_root_of_a_fresh_reply_in_an_old_thread(self, mock_gql, *_):
        old = _thread(False, [
            _node(1, "reviewer", "2025-01-01T00:00:00Z"),
            _node(2, "agent-account", "2025-01-02T00:00:00Z", reply_to=1),
            _node(3, "reviewer", "2026-12-01T00:00:00Z", reply_to=1),
        ])
        busy = [_thread(False, [_node(1000 + i, "reviewer", f"2026-06-{(i % 28) + 1:02d}T{i % 24:02d}:00:00Z")])
                for i in range(review_threads.MAX_COMMENTS)]
        mock_gql.return_value = _response(busy + [old])

        result = server.github_pr_review_comments(pr_number=7)

        ids = [c["id"] for c in result["comments"]]
        self.assertIn(3, ids)
        self.assertIn(1, ids)
        self.assertNotIn(2, ids)
        self.assertEqual(review_threads.MAX_COMMENTS + 1, result["count"])
        root = next(c for c in result["comments"] if c["id"] == 1)
        self.assertFalse(root["thread_answered"])
        self.assertEqual(3, ids[0])
        self.assertEqual(1, ids[-1])


_CASES_PATH = os.path.join(_MANAGER_DIR, "..", "..", "ci", "testdata",
                           "review-thread-cases.json")


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
class TestAnsweredByMarker(unittest.TestCase):
    """A thread is answered by the agent reply marker, never by the login:
    agents post through the owner's account, so an owner comment must not read
    as answered."""

    def setUp(self):
        _grant_all_scopes()

    def test_marker_matches_the_shared_fixture(self, *_):
        with open(_CASES_PATH, encoding="utf-8") as handle:
            cases = json.load(handle)
        self.assertEqual(cases["marker"], review_threads.AGENT_REPLY_MARKER)

    def test_every_shared_case(self, *_):
        with open(_CASES_PATH, encoding="utf-8") as handle:
            cases = json.load(handle)["cases"]
        for case in cases:
            bodies = [c["body"] for c in case["comments"]]
            association = case["comments"][-1].get("association") if bodies else None
            self.assertEqual(case["answered"],
                             review_threads.is_answered(bodies, latest_association=association),
                             msg=case["name"])

    @patch.object(server, "_github_graphql_request")
    def test_owner_root_with_no_reply_is_unanswered(self, mock_gql, *_):
        mock_gql.return_value = _response(
            [_thread(False, [_node(10, "owner", "2026-12-16T00:00:00Z")])], viewer="owner")

        root = server.github_pr_review_comments(pr_number=7)["comments"][0]

        self.assertEqual("owner", root["thread_last_author"])
        self.assertFalse(root["thread_answered"])

    @patch.object(server, "_github_graphql_request")
    def test_owner_reply_without_marker_is_unanswered(self, mock_gql, *_):
        mock_gql.return_value = _response([_thread(False, [
            _node(10, "owner", "2026-12-16T00:00:00Z"),
            _node(11, "owner", "2026-12-16T01:00:00Z", reply_to=10),
        ])], viewer="owner")

        root = next(c for c in server.github_pr_review_comments(pr_number=7)["comments"]
                    if c["id"] == 10)

        self.assertFalse(root["thread_answered"])

    @patch.object(server, "_github_graphql_request")
    def test_comment_quoting_the_marker_is_unanswered(self, mock_gql, *_):
        follow_up = _node(11, "owner", "2026-12-16T01:00:00Z", reply_to=10)
        follow_up["body"] = ("Why does %s show up here? Still broken."
                             % review_threads.AGENT_REPLY_MARKER)
        mock_gql.return_value = _response([_thread(False, [
            _node(10, "owner", "2026-12-16T00:00:00Z"), follow_up])], viewer="owner")

        root = next(c for c in server.github_pr_review_comments(pr_number=7)["comments"]
                    if c["id"] == 10)

        self.assertFalse(root["thread_answered"])

    @patch.object(server, "_github_graphql_request")
    def test_marked_reply_under_the_owner_login_is_answered(self, mock_gql, *_):
        reply = _node(11, "owner", "2026-12-16T01:00:00Z", reply_to=10)
        reply["body"] = review_threads.with_marker("Renamed.")
        mock_gql.return_value = _response([_thread(False, [
            _node(10, "owner", "2026-12-16T00:00:00Z"), reply])], viewer="owner")

        root = next(c for c in server.github_pr_review_comments(pr_number=7)["comments"]
                    if c["id"] == 10)

        self.assertTrue(root["thread_answered"])

    @patch.object(server, "_github_graphql_request")
    def test_marked_reply_from_an_outside_account_is_unanswered(self, mock_gql, *_):
        for association in ("NONE", "CONTRIBUTOR", "FIRST_TIME_CONTRIBUTOR", None):
            with self.subTest(association=association):
                reply = _node(11, "outsider", "2026-12-16T01:00:00Z", reply_to=10)
                reply["body"] = review_threads.with_marker("Looks fine to me.")
                if association is None:
                    del reply["authorAssociation"]
                else:
                    reply["authorAssociation"] = association
                mock_gql.return_value = _response([_thread(False, [
                    _node(10, "owner", "2026-12-16T00:00:00Z"), reply])], viewer="owner")

                root = next(c for c in server.github_pr_review_comments(pr_number=7)["comments"]
                            if c["id"] == 10)

                self.assertFalse(root["thread_answered"])

    def test_marker_is_added_once(self, *_):
        once = review_threads.with_marker("Fixed.")
        self.assertEqual(once, review_threads.with_marker(once))
        self.assertTrue(once.endswith(review_threads.AGENT_REPLY_MARKER))


class TestNewestWithRoots(unittest.TestCase):
    """``newest_with_roots`` selects the newest comments and every root they reach."""

    @staticmethod
    def _c(cid, created, reply_to=None, root=None):
        return {"id": cid, "created_at": created, "in_reply_to_id": reply_to,
                "thread_root_id": root if root is not None else (reply_to or cid)}

    def test_under_limit_returns_everything_newest_first(self):
        comments = [self._c(1, "2026-01-01"), self._c(2, "2026-01-03", 1),
                    self._c(3, "2026-01-02")]
        self.assertEqual([2, 3, 1],
                         [c["id"] for c in review_threads.newest_with_roots(comments, 10)])

    def test_empty_input(self):
        self.assertEqual([], review_threads.newest_with_roots([], 5))

    def test_zero_limit_selects_nothing(self):
        self.assertEqual([], review_threads.newest_with_roots(
            [self._c(1, "2026-01-01")], 0))

    def test_root_already_selected_is_not_duplicated(self):
        comments = [self._c(1, "2026-01-02"), self._c(2, "2026-01-03", 1),
                    self._c(3, "2026-01-01")]
        self.assertEqual([2, 1],
                         [c["id"] for c in review_threads.newest_with_roots(comments, 2)])

    def test_reply_to_a_reply_brings_the_thread_root(self):
        comments = [self._c(1, "2026-01-01"), self._c(2, "2026-01-02", 1),
                    self._c(3, "2026-01-05", 2, root=1), self._c(4, "2026-01-04")]
        self.assertEqual([3, 1],
                         [c["id"] for c in review_threads.newest_with_roots(comments, 1)])

    def test_reply_whose_parent_was_not_read_still_brings_the_root(self):
        comments = [self._c(1, "2026-01-01"), self._c(3, "2026-01-05", 2, root=1),
                    self._c(4, "2026-01-04")]
        self.assertEqual([3, 1],
                         [c["id"] for c in review_threads.newest_with_roots(comments, 1)])

    def test_reply_whose_root_is_absent_is_kept_alone(self):
        comments = [self._c(5, "2026-01-05", 99), self._c(4, "2026-01-04")]
        self.assertEqual([5],
                         [c["id"] for c in review_threads.newest_with_roots(comments, 1)])


class TestCompanionAgentLogin(unittest.TestCase):
    """Merging companion PR listings keeps the ``agent_login`` of review comments."""

    def test_differing_logins_are_kept_per_repository_only(self):
        listings = {
            ("owner", "repo"): {"ok": True, "comments": [{"id": 1}],
                                "agent_login": "primary-account"},
            ("other", "dep"): {"ok": True, "comments": [{"id": 2}],
                               "agent_login": "other-org-account"},
        }
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "comments", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: listings[(o, r)])

        self.assertNotIn("agent_login", result)
        self.assertEqual(["primary-account", "other-org-account"],
                         [p["agent_login"] for p in result["prs"]])

    def test_agent_login_survives_companion_merge(self):
        listings = {
            ("owner", "repo"): {"ok": True, "comments": [{"id": 1}],
                                "agent_login": "agent-account"},
            ("other", "dep"): {"ok": True, "comments": [{"id": 2}],
                               "agent_login": "agent-account"},
        }
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "comments", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: listings[(o, r)])

        self.assertEqual("agent-account", result["agent_login"])
        self.assertEqual(["agent-account", "agent-account"],
                         [p["agent_login"] for p in result["prs"]])
        self.assertEqual(2, result["count"])

    def test_listing_without_agent_login_adds_no_field(self):
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "reviews", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: {"ok": True, "reviews": [{"id": n}]})

        self.assertNotIn("agent_login", result)
        self.assertFalse(any("agent_login" in p for p in result["prs"]))
        self.assertEqual(2, result["count"])

    def test_agent_login_from_companion_when_primary_failed(self):
        listings = {
            ("owner", "repo"): {"ok": False, "error": "boom"},
            ("other", "dep"): {"ok": True, "comments": [], "agent_login": "agent-account"},
        }
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "comments", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: listings[(o, r)])

        self.assertEqual("agent-account", result["agent_login"])
        self.assertEqual("boom", result["prs"][0]["error"])


if __name__ == "__main__":
    unittest.main()
