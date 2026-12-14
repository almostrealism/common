"""Tests for the PR tools' coverage of companion PRs in dependent repositories.

A workstream with dependent repositories has the same branch open in several
repositories. Asked about review feedback without an explicit ``org``/``repo``,
the PR tools must answer for every repository's open PR, so a clean primary PR
can never hide an open thread on a companion PR.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import github_api  # noqa: E402

BRANCH = "feature/shared-work"
WORKSTREAM = {
    "workstreamId": "ws-companion",
    "repoUrl": "git@github.com:example-org/app-primary.git",
    "defaultBranch": BRANCH,
    "dependentRepos": ["https://github.com/example-lib/framework-dep.git"],
}
PRIMARY_PR = {"number": 11, "title": "Primary", "state": "open",
              "html_url": "https://github.com/example-org/app-primary/pull/11"}
COMPANION_PR = {"number": 42, "title": "Companion", "state": "open",
                "html_url": "https://github.com/example-lib/framework-dep/pull/42"}


def _thread(comment_id, body, resolved=False):
    return {"isResolved": resolved, "comments": {"nodes": [{
        "databaseId": comment_id, "path": "src/Thing.java", "line": 3,
        "body": body, "author": {"login": "reviewer"},
        "createdAt": "2026-12-01T00:00:00Z"}]}}


def _threads(nodes):
    return {"data": {"repository": {"pullRequest": {"reviewThreads": {
        "pageInfo": {"hasNextPage": False, "endCursor": None},
        "nodes": nodes}}}}}


class FakeGithub:
    """A GitHub proxy holding one open PR per repository, recording the org
    each request was routed through."""

    def __init__(self, primary_threads, companion_threads, primary_pr=PRIMARY_PR):
        self.threads = {("example-org", "app-primary"): primary_threads,
                        ("example-lib", "framework-dep"): companion_threads}
        self.prs = {"example-org/app-primary": primary_pr,
                    "example-lib/framework-dep": COMPANION_PR}
        self.routed_orgs = []

    def request(self, method, path, payload=None, timeout=15):
        self.routed_orgs.append((path, github_api._current_github_org.get()))
        for repo, pr in self.prs.items():
            if path.startswith(f"/repos/{repo}/pulls?"):
                return [pr] if pr else []
            if pr and path == f"/repos/{repo}/issues/{pr['number']}/comments":
                return [{"id": pr["number"] * 10, "body": f"note on {repo}",
                         "user": {"login": "someone"}, "created_at": "2026-12-01"}]
        return {"ok": False, "error": f"unexpected path {path}"}

    def graphql(self, query, variables):
        self.routed_orgs.append(("graphql", github_api._current_github_org.get()))
        return _threads(self.threads[(variables["owner"], variables["repo"])])

    def reviews(self, owner, repo, pr_number):
        return [{"id": pr_number, "user": {"login": "copilot"}, "state": "COMMENTED",
                 "submitted_at": "2026-12-01", "commit_id": "abc",
                 "body": f"overview for {owner}/{repo}"}]


class TestCompanionPrCoverage(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()

    def _run(self, fake, call):
        with patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
             patch.object(server, "_resolve_github_repo",
                          return_value=("example-org", "app-primary", BRANCH, None)), \
             patch.object(server, "_github_request", side_effect=fake.request), \
             patch.object(server, "_github_graphql_request", side_effect=fake.graphql), \
             patch.object(server, "_list_pr_reviews", side_effect=fake.reviews):
            return call()

    def test_review_comments_include_companion_thread_when_primary_is_clean(self):
        fake = FakeGithub([], [_thread(901, "truncation defeats the guard")])
        result = self._run(fake, lambda: server.github_pr_review_comments(
            workstream_id="ws-companion"))
        self.assertTrue(result["ok"])
        self.assertEqual(1, result["count"])
        comment = result["comments"][0]
        self.assertEqual("example-lib/framework-dep", comment["repo"])
        self.assertEqual(42, comment["pr_number"])
        self.assertEqual(901, comment["id"])
        by_repo = {p["repo"]: p for p in result["prs"]}
        self.assertEqual(0, by_repo["example-org/app-primary"]["count"])
        self.assertEqual(11, by_repo["example-org/app-primary"]["number"])
        self.assertEqual(1, by_repo["example-lib/framework-dep"]["count"])

    def test_companion_requests_route_through_the_companion_org(self):
        fake = FakeGithub([_thread(1, "primary")], [_thread(2, "companion")])
        self._run(fake, lambda: server.github_pr_review_comments(
            workstream_id="ws-companion"))
        self.assertIn(("graphql", "example-lib"), fake.routed_orgs)
        companion_lookups = [org for path, org in fake.routed_orgs
                             if path.startswith("/repos/example-lib/")]
        self.assertEqual(["example-lib"], companion_lookups)

    def test_explicit_org_repo_reads_only_that_repository(self):
        fake = FakeGithub([], [_thread(3, "companion")])
        result = self._run(fake, lambda: server.github_pr_review_comments(
            pr_number=11, org="example-org", repo="app-primary"))
        self.assertEqual(0, result["count"])
        self.assertNotIn("prs", result)

    def test_primary_without_open_pr_still_reports_companion(self):
        fake = FakeGithub([], [_thread(4, "companion only")], primary_pr=None)
        result = self._run(fake, lambda: server.github_pr_review_comments(
            workstream_id="ws-companion"))
        self.assertEqual(1, result["count"])
        primary = result["prs"][0]
        self.assertEqual("example-org/app-primary", primary["repo"])
        self.assertFalse(primary["found"])

    def test_pr_find_lists_every_repository(self):
        fake = FakeGithub([], [])
        result = self._run(fake, lambda: server.github_pr_find(
            workstream_id="ws-companion"))
        self.assertEqual(11, result["number"])
        self.assertEqual(
            [("example-org/app-primary", 11), ("example-lib/framework-dep", 42)],
            [(p["repo"], p["number"]) for p in result["prs"]])

    def test_reviews_and_conversation_are_labelled_by_repo(self):
        fake = FakeGithub([], [])
        reviews = self._run(fake, lambda: server.github_pr_reviews(
            workstream_id="ws-companion"))
        self.assertEqual({"example-org/app-primary", "example-lib/framework-dep"},
                         {r["repo"] for r in reviews["reviews"]})
        conversation = self._run(fake, lambda: server.github_pr_conversation(
            workstream_id="ws-companion"))
        self.assertEqual(2, conversation["count"])
        self.assertEqual({11, 42}, {c["pr_number"] for c in conversation["comments"]})

    def test_workstream_without_dependents_keeps_the_single_repo_shape(self):
        fake = FakeGithub([_thread(5, "primary")], [])
        single = dict(WORKSTREAM, dependentRepos=[])
        with patch.object(server, "_find_workstream", return_value=single), \
             patch.object(server, "_resolve_github_repo",
                          return_value=("example-org", "app-primary", BRANCH, None)), \
             patch.object(server, "_github_request", side_effect=fake.request), \
             patch.object(server, "_github_graphql_request", side_effect=fake.graphql):
            result = server.github_pr_review_comments(
                pr_number=11, workstream_id="ws-companion")
        self.assertEqual(1, result["count"])
        self.assertNotIn("prs", result)
        self.assertNotIn("repo", result["comments"][0])


if __name__ == "__main__":
    unittest.main()
