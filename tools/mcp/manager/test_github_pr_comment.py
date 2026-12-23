"""Tests for ``github_pr_comment``, the top-level PR conversation comment.

It posts through the controller proxy to ``POST …/issues/{number}/comments``
and is refused, before anything reaches GitHub, when the body carries a
private link, when the org is outside the caller's workspace scope, or when
the workstream's round is archived. Link literals are assembled from fragments
so this file contains no intact private link.
"""

import os
import sys
import tempfile
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402

_CODE_SESSION_URL = "https://" + "claude" + ".ai" + "/code/" + "session_" + "fakefake1234"
_LIVE = {"workstreamId": "ws-live", "defaultBranch": "feature/live",
         "repoUrl": "git@github.com:org/repo.git"}
_ARCHIVED = {"workstreamId": "ws-arch", "archived": True,
             "defaultBranch": "qa/retro-x"}


class FakeConversation:
    """A pull request's conversation: comments posted to it are listed back."""

    def __init__(self):
        self.comments = []
        self.requests = []

    def __call__(self, method, path, payload=None, timeout=15):
        self.requests.append((method, path, payload))
        if path != "/repos/org/repo/issues/7/comments":
            raise AssertionError(f"unexpected request {method} {path}")
        if method == "POST":
            comment = {"id": 900 + len(self.comments), "body": payload["body"],
                       "user": {"login": "agent"}, "created_at": "2026-12-23T00:00:00Z",
                       "html_url": "https://github.com/org/repo/pull/7#issuecomment-900"}
            self.comments.append(comment)
            return comment
        return list(self.comments)


@patch.object(server, "_resolve_github_repo",
              return_value=("org", "repo", "feature/live", None))
class GithubPrCommentTest(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()
        log = tempfile.NamedTemporaryFile(suffix=".jsonl", delete=False)
        log.close()
        os.environ["AR_PRIVATE_LINK_INCIDENT_LOG"] = log.name
        self.addCleanup(os.unlink, log.name)
        self.addCleanup(os.environ.pop, "AR_PRIVATE_LINK_INCIDENT_LOG", None)
        patcher = patch.object(server, "_find_workstream", return_value=_LIVE)
        self.find = patcher.start()
        self.addCleanup(patcher.stop)

    def test_a_comment_is_posted_and_read_back_by_the_conversation(self, _):
        fake = FakeConversation()
        with patch.object(server, "_github_request", side_effect=fake):
            result = server.github_pr_comment(
                pr_number=7, body="Local failures explained.", workstream_id="ws-live")
            conversation = server.github_pr_conversation(
                pr_number=7, org="org", repo="repo")
        self.assertTrue(result["ok"], result)
        self.assertEqual(result["id"], 900)
        self.assertEqual(result["pr_number"], 7)
        self.assertEqual(fake.requests[0], (
            "POST", "/repos/org/repo/issues/7/comments",
            {"body": "Local failures explained."}))
        self.assertEqual([c["body"] for c in conversation["comments"]],
                         ["Local failures explained."])

    def test_a_private_link_is_refused_before_github(self, _):
        with patch.object(server, "_github_request") as mock_gh:
            result = server.github_pr_comment(
                pr_number=7, body="Details at " + _CODE_SESSION_URL,
                workstream_id="ws-live")
        self.assertFalse(result["ok"])
        self.assertEqual(result.get("blocked"), "private_link")
        mock_gh.assert_not_called()

    def test_an_attribution_credit_is_refused_before_github(self, _):
        with patch.object(server, "_github_request") as mock_gh:
            result = server.github_pr_comment(
                pr_number=7, body="Notes.\n\nGenerated with " + "Claude" + " Code",
                workstream_id="ws-live")
        self.assertFalse(result["ok"])
        self.assertEqual(result.get("blocked"), "private_link")
        mock_gh.assert_not_called()

    def test_an_out_of_scope_org_is_refused(self, _):
        with patch.object(server, "_require_org_in_scope",
                          side_effect=PermissionError("out of scope")) as gate, \
                patch.object(server, "_github_request") as mock_gh:
            with self.assertRaises(PermissionError):
                server.github_pr_comment(pr_number=7, body="Hi", org="other", repo="repo")
        gate.assert_called_once_with("other")
        mock_gh.assert_not_called()

    def test_without_the_github_scope_nothing_is_posted(self, _):
        server._set_scopes(["read"])
        with patch.object(server, "_github_request") as mock_gh:
            with self.assertRaises(PermissionError):
                server.github_pr_comment(pr_number=7, body="Hi", workstream_id="ws-live")
        mock_gh.assert_not_called()

    def test_an_archived_workstream_is_refused(self, _):
        self.find.return_value = _ARCHIVED
        with patch.object(server, "_github_request") as mock_gh:
            result = server.github_pr_comment(
                pr_number=7, body="Hi", workstream_id="ws-arch")
        self.assertFalse(result["ok"])
        self.assertIn("Cannot comment on a pull request", result["error"])
        self.assertIn("archived", result["error"])
        mock_gh.assert_not_called()

    def test_an_archived_round_branch_is_refused(self, _):
        with patch.object(server, "_find_workstream_by_branch",
                          return_value=_ARCHIVED), \
                patch.object(server, "_github_request") as mock_gh:
            result = server.github_pr_comment(
                pr_number=7, body="Hi", workstream_id="ws-live", branch="qa/retro-x")
        self.assertFalse(result["ok"])
        self.assertIn("archived", result["error"])
        mock_gh.assert_not_called()

    def test_the_workstreams_own_branch_is_not_looked_up_as_another_round(self, _):
        fake = FakeConversation()
        with patch.object(server, "_find_workstream_by_branch",
                          return_value=_ARCHIVED) as by_branch, \
                patch.object(server, "_github_request", side_effect=fake):
            result = server.github_pr_comment(
                pr_number=7, body="Hi", workstream_id="ws-live", branch="feature/live")
        self.assertTrue(result["ok"], result)
        self.assertEqual(result["id"], 900)
        by_branch.assert_not_called()

    def test_an_answer_without_a_comment_id_is_not_reported_as_posted(self, _):
        for answer in ({"ok": True, "status": 201, "text": ""}, None, []):
            with patch.object(server, "_github_request", return_value=answer):
                result = server.github_pr_comment(
                    pr_number=7, body="Hi", workstream_id="ws-live")
            self.assertFalse(result["ok"], answer)
            self.assertEqual(result["error"],
                             "GitHub did not return the posted comment")

    def test_an_empty_body_or_bad_number_is_refused(self, _):
        with patch.object(server, "_github_request") as mock_gh:
            for kwargs in ({"pr_number": 7, "body": "  "},
                           {"pr_number": 0, "body": "Hi"},
                           {"pr_number": True, "body": "Hi"}):
                self.assertFalse(server.github_pr_comment(**kwargs)["ok"], kwargs)
        mock_gh.assert_not_called()

    def test_a_refusal_names_the_missing_permission(self, _):
        refusal = server.github_api.permission_error(
            "POST", "/repos/org/repo/issues/7/comments",
            {"ok": False, "error": "GitHub returned HTTP 403: Resource not "
                                   "accessible by personal access token"})
        with patch.object(server, "_github_request", return_value=refusal):
            result = server.github_pr_comment(pr_number=7, body="Hi",
                                              workstream_id="ws-live")
        self.assertFalse(result["ok"])
        self.assertIn("Pull requests: Read and write", result["error"])


if __name__ == "__main__":
    unittest.main()
