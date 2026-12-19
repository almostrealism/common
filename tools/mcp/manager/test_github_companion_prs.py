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

from manager_test_support import server, _grant_all_scopes, _reset_workspace_cache  # noqa: E402
import github_api  # noqa: E402
import workspace_map  # noqa: E402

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
        self.failing_listings = set()

    def request(self, method, path, payload=None, timeout=15):
        self.routed_orgs.append((path, github_api._current_github_org.get()))
        for repo, pr in self.prs.items():
            if path.startswith(f"/repos/{repo}/pulls?") and repo in self.failing_listings:
                return {"ok": False, "error": f"listing {repo} failed"}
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

    def test_pr_find_still_lists_companions_when_primary_lookup_fails(self):
        fake = FakeGithub([], [])
        fake.failing_listings.add("example-org/app-primary")
        result = self._run(fake, lambda: server.github_pr_find(
            workstream_id="ws-companion"))
        self.assertTrue(result["ok"])
        self.assertFalse(result["found"])
        self.assertIn("error", result)
        primary, companion = result["prs"]
        self.assertEqual("example-org/app-primary", primary["repo"])
        self.assertFalse(primary["found"])
        self.assertEqual(result["error"], primary["error"])
        self.assertEqual(("example-lib/framework-dep", 42),
                         (companion["repo"], companion["number"]))

    def test_pr_find_without_companions_returns_primary_lookup_error(self):
        fake = FakeGithub([], [])
        fake.failing_listings.add("example-org/app-primary")
        single = dict(WORKSTREAM, dependentRepos=[])
        with patch.object(server, "_find_workstream", return_value=single):
            result = self._run_without_workstream(fake, lambda: server.github_pr_find(
                workstream_id="ws-companion"))
        self.assertFalse(result["ok"])
        self.assertNotIn("prs", result)

    def test_listings_still_read_companions_when_primary_lookup_fails(self):
        fake = FakeGithub([_thread(1, "primary")], [_thread(5, "companion survives")])
        fake.failing_listings.add("example-org/app-primary")
        for tool, key in ((server.github_pr_review_comments, "comments"),
                          (server.github_pr_reviews, "reviews"),
                          (server.github_pr_conversation, "comments")):
            result = self._run(fake, lambda t=tool: t(workstream_id="ws-companion"))
            self.assertTrue(result["ok"], tool.__name__)
            self.assertEqual(1, result["count"], tool.__name__)
            self.assertEqual({"example-lib/framework-dep"},
                             {item["repo"] for item in result[key]}, tool.__name__)
            primary, companion = result["prs"]
            self.assertEqual("example-org/app-primary", primary["repo"])
            self.assertFalse(primary["found"])
            self.assertEqual("listing example-org/app-primary failed", primary["error"])
            self.assertNotIn("count", primary)
            self.assertEqual((42, 1), (companion["number"], companion["count"]))

    def test_listing_without_companions_returns_primary_lookup_error(self):
        fake = FakeGithub([], [])
        fake.failing_listings.add("example-org/app-primary")
        single = dict(WORKSTREAM, dependentRepos=[])
        with patch.object(server, "_find_workstream", return_value=single):
            result = self._run_without_workstream(fake, lambda: server.github_pr_review_comments(
                workstream_id="ws-companion"))
        self.assertFalse(result["ok"])
        self.assertEqual("listing example-org/app-primary failed", result["error"])
        self.assertNotIn("prs", result)

    def test_non_github_dependent_repositories_are_skipped(self):
        import companion_prs
        hosted = dict(WORKSTREAM, dependentRepos=[
            "git@gitlab.com:example-lib/framework-dep.git",
            "https://bitbucket.org/example-lib/other.git",
            "git@github.com:example-lib/framework-dep.git",
        ])
        with patch.object(server, "_find_workstream", return_value=hosted):
            self.assertEqual([("example-lib", "framework-dep")],
                             companion_prs.companion_repos("ws-companion", "", ""))
        gitlab_only = dict(WORKSTREAM, dependentRepos=[
            "git@gitlab.com:example-lib/framework-dep.git"])
        with patch.object(server, "_find_workstream", return_value=gitlab_only):
            self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""))

    def test_dependent_on_another_host_with_github_in_its_path_is_skipped(self):
        import companion_prs
        mirrored = dict(WORKSTREAM, dependentRepos=[
            "https://mirror.example/github.com/example-lib/framework-dep.git"])
        with patch.object(server, "_find_workstream", return_value=mirrored):
            self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""))

    def test_dependent_that_is_not_exactly_a_repository_url_is_skipped(self):
        import companion_prs
        for url in ("https://github.com/example-lib/framework-dep/pull/42",
                    "https://github.com/example-lib/framework-dep/tree/main",
                    "https://github.com/example-lib/framework-dep?tab=readme",
                    "https://github.com/example-lib/framework-dep.git#main",
                    "git@github.com:example-lib/framework-dep.git/extra",
                    "https://github.com/example-lib/.git"):
            self.assertIsNone(github_api._extract_owner_repo(url), url)
            with patch.object(server, "_find_workstream",
                              return_value=dict(WORKSTREAM, dependentRepos=[url])):
                self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""), url)
        for url in ("https://github.com/example-lib/framework-dep.git/",
                    "  git@github.com:example-lib/framework-dep  "):
            self.assertEqual(("example-lib", "framework-dep"),
                             github_api._extract_owner_repo(url), url)

    def test_pr_find_reports_invalid_state_even_with_companions(self):
        fake = FakeGithub([], [])
        result = self._run(fake, lambda: server.github_pr_find(
            workstream_id="ws-companion", state="bogus"))
        self.assertFalse(result["ok"])
        self.assertIn("Invalid state 'bogus'", result["error"])
        self.assertNotIn("prs", result)
        self.assertEqual([], fake.routed_orgs)

    def _run_without_workstream(self, fake, call):
        """Like ``_run`` but leaves ``_find_workstream`` to the caller's patch."""
        with patch.object(server, "_resolve_github_repo",
                          return_value=("example-org", "app-primary", BRANCH, None)), \
             patch.object(server, "_github_request", side_effect=fake.request), \
             patch.object(server, "_github_graphql_request", side_effect=fake.graphql), \
             patch.object(server, "_list_pr_reviews", side_effect=fake.reviews):
            return call()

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

    def test_failed_primary_listing_still_reports_companions(self):
        fake = FakeGithub([], [_thread(6, "companion survives")])
        primary_failure = {"ok": False, "error": "primary listing failed"}

        def graphql(query, variables):
            if variables["owner"] == "example-org":
                return primary_failure
            return fake.graphql(query, variables)

        with patch.object(server, "_github_graphql_request", side_effect=graphql):
            result = self._run_without_graphql(fake, lambda: server.github_pr_review_comments(
                workstream_id="ws-companion"))
        self.assertTrue(result["ok"])
        self.assertEqual(1, result["count"])
        self.assertEqual(6, result["comments"][0]["id"])
        by_repo = {p["repo"]: p for p in result["prs"]}
        self.assertIn("error", by_repo["example-org/app-primary"])
        self.assertNotIn("count", by_repo["example-org/app-primary"])
        self.assertEqual(1, by_repo["example-lib/framework-dep"]["count"])

    def test_companion_without_open_pr_reports_zero_count(self):
        fake = FakeGithub([_thread(7, "primary")], [])
        fake.prs["example-lib/framework-dep"] = None
        result = self._run(fake, lambda: server.github_pr_review_comments(
            workstream_id="ws-companion"))
        by_repo = {p["repo"]: p for p in result["prs"]}
        companion = by_repo["example-lib/framework-dep"]
        self.assertFalse(companion["found"])
        self.assertEqual(0, companion["count"])
        self.assertNotIn("error", companion)
        self.assertEqual(1, by_repo["example-org/app-primary"]["count"])

    def test_scoped_caller_skips_dependent_org_of_another_workspace(self):
        fake = FakeGithub([_thread(8, "primary")], [_thread(9, "foreign")])
        orgs = {"example-org": {"T-OWN"}, "example-lib": {"T-OTHER"}}
        with patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]), \
             patch.object(workspace_map, "_workspaces_naming_org",
                          side_effect=lambda o: orgs.get(o, set())), \
             patch.object(server, "_workspace_for_workstream", return_value="T-OWN"):
            result = self._run(fake, lambda: server.github_pr_review_comments(
                workstream_id="ws-companion"))
        self.assertEqual(1, result["count"])
        self.assertNotIn("prs", result)
        self.assertNotIn(("graphql", "example-lib"), fake.routed_orgs)

    def test_scoped_caller_reads_dependent_org_of_its_own_workspace(self):
        fake = FakeGithub([], [_thread(10, "companion")])
        with patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]), \
             patch.object(workspace_map, "_workspaces_naming_org", return_value={"T-OWN"}), \
             patch.object(server, "_workspace_for_workstream", return_value="T-OWN"):
            result = self._run(fake, lambda: server.github_pr_review_comments(
                workstream_id="ws-companion"))
        self.assertEqual(1, result["count"])
        self.assertEqual("example-lib/framework-dep", result["comments"][0]["repo"])

    def test_scoped_caller_skips_dependent_org_when_ownership_is_unconfirmed(self):
        """A stale map naming no workspace for the org, or a workstream whose
        own workspace does not resolve, is not read as an unclaimed org."""
        import companion_prs
        cases = [(set(), "T-OWN"), ({"T-OWN"}, None), (set(), None), (None, "T-OWN")]
        for claimed, own in cases:
            with patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
                 patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]), \
                 patch.object(workspace_map, "_workspaces_naming_org", return_value=claimed), \
                 patch.object(server, "_workspace_for_workstream", return_value=own):
                self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""),
                                 (claimed, own))

    def test_dependent_repos_reports_what_the_scope_check_left_out(self):
        """A repository left out by the scope check is returned as unconfirmed,
        so a caller that must fail closed can tell it from no companion."""
        import companion_prs
        configured = [github_api._extract_owner_repo(url)
                      for url in WORKSTREAM["dependentRepos"]]
        with patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
             patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]), \
             patch.object(workspace_map, "_workspaces_naming_org", return_value=None), \
             patch.object(server, "_workspace_for_workstream", return_value="T-OWN"):
            self.assertEqual(([], configured, None),
                             companion_prs.dependent_repos("ws-companion", "", ""))
        with patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
             patch.object(server, "_get_workspace_scopes", return_value=[]):
            self.assertEqual((configured, [], None),
                             companion_prs.dependent_repos("ws-companion", "", ""))
            self.assertEqual(([], [], None),
                             companion_prs.dependent_repos("ws-companion", "org", "r"))

    def test_dependent_repos_reports_an_unreadable_workstream(self):
        """A workstream that resolves but cannot be read (the controller failed,
        or it is out of scope) leaves its companions unknown, which is reported
        as an error rather than as a workstream with no dependents."""
        import companion_prs
        with patch.object(server, "_find_workstream", return_value=None):
            readable, unconfirmed, error = companion_prs.dependent_repos(
                "ws-companion", "", "")
            self.assertEqual(([], []), (readable, unconfirmed))
            self.assertEqual("workstream ws-companion could not be read, so its "
                             "dependent repositories are unknown", error)
            self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""))
        with patch.object(server, "_find_workstream", return_value=None) as find, \
             patch.object(server, "_get_token_workstream_id", return_value=None):
            self.assertEqual(([], [], None), companion_prs.dependent_repos("", "", ""))
            find.assert_not_called()

    def test_dependent_repos_reports_a_malformed_dependent_list(self):
        """A dependentRepos that is not a list of strings leaves the companions
        unknown, so it is reported as an error, never read as no dependents;
        a missing or null field still means no dependents."""
        import companion_prs
        for malformed in ("https://github.com/example-lib/framework-dep.git",
                          {"url": "https://github.com/example-lib/framework-dep.git"},
                          ["https://github.com/example-lib/framework-dep.git", 7]):
            with patch.object(server, "_find_workstream",
                              return_value=dict(WORKSTREAM, dependentRepos=malformed)):
                self.assertEqual(
                    ([], [], "workstream ws-companion lists its dependent "
                             "repositories in an unreadable form, so they are unknown"),
                    companion_prs.dependent_repos("ws-companion", "", ""), malformed)
        absent = {k: v for k, v in WORKSTREAM.items() if k != "dependentRepos"}
        for ws in (absent, dict(WORKSTREAM, dependentRepos=None)):
            with patch.object(server, "_find_workstream", return_value=ws):
                self.assertEqual(([], [], None),
                                 companion_prs.dependent_repos("ws-companion", "", ""))

    def test_dependent_repos_reports_an_unparseable_entry(self):
        """An entry that is not a GitHub repository URL names a dependency that
        was never inspected, so it is an error alongside the entries that did
        parse; a listing tool still reads only those."""
        import companion_prs
        for bad in ("git@gitlab.com:example-lib/other.git",
                    "https://github.com/example-lib/framework-dep/pull/42", ""):
            mixed = dict(WORKSTREAM, dependentRepos=[
                bad, "git@github.com:example-lib/framework-dep.git"])
            with patch.object(server, "_find_workstream", return_value=mixed):
                self.assertEqual(
                    ([("example-lib", "framework-dep")], [],
                     "workstream ws-companion lists 1 dependent repository "
                     "entr(ies) that are not GitHub repository URLs, so those "
                     "dependencies are unknown"),
                    companion_prs.dependent_repos("ws-companion", "", ""), bad)
                self.assertEqual([("example-lib", "framework-dep")],
                                 companion_prs.companion_repos("ws-companion", "", ""))

    def test_dependent_listed_twice_in_different_case_is_covered_once(self):
        """GitHub matches owner and repository without regard to case, so a
        repository listed twice is read once, under its first spelling."""
        import companion_prs
        doubled = dict(WORKSTREAM, dependentRepos=[
            "https://github.com/Example-Lib/Framework-Dep.git",
            "git@github.com:example-lib/framework-dep.git",
            "https://github.com/example-lib/other-dep.git"])
        with patch.object(server, "_find_workstream", return_value=doubled), \
             patch.object(server, "_get_workspace_scopes", return_value=[]):
            self.assertEqual([("Example-Lib", "Framework-Dep"), ("example-lib", "other-dep")],
                             companion_prs.companion_repos("ws-companion", "", ""))

    def test_scoped_caller_skips_dependent_org_claimed_by_several_workspaces(self):
        with patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
             patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]), \
             patch.object(workspace_map, "_workspaces_naming_org",
                          return_value={"T-OWN", "T-OTHER"}), \
             patch.object(server, "_workspace_for_workstream", return_value="T-OWN"):
            import companion_prs
            self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""))

    def test_scope_check_ignores_the_case_of_the_dependent_org(self):
        """An owner spelled in other case in a dependent URL is still the org
        another workspace claims, so it is skipped rather than read as unclaimed."""
        import companion_prs
        registered = [
            {"workstreamId": "ws-companion", "workspaceId": "T-OWN",
             "repoUrl": WORKSTREAM["repoUrl"]},
            {"workstreamId": "ws-foreign", "workspaceId": "T-OTHER",
             "repoUrl": "git@github.com:example-lib/library.git"},
        ]
        recased = dict(WORKSTREAM, dependentRepos=[
            "https://github.com/EXAMPLE-LIB/framework-dep.git",
            "https://github.com/Example-Org/app-tools.git"])
        _reset_workspace_cache()
        try:
            with patch.object(server, "_controller_get", return_value=registered), \
                 patch.object(server, "_find_workstream", return_value=recased), \
                 patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]):
                self.assertEqual({"T-OTHER"}, server._workspaces_for_org("EXAMPLE-LIB"))
                self.assertEqual([("Example-Org", "app-tools")],
                                 companion_prs.companion_repos("ws-companion", "", ""))
        finally:
            _reset_workspace_cache()

    def test_scoped_caller_skips_dependent_org_another_workspace_names_as_a_dependency(self):
        """An org another workspace names only in its dependentRepos is still
        claimed by that workspace, so it is not read through its token."""
        import companion_prs
        registered = [
            {"workstreamId": "ws-companion", "workspaceId": "T-OWN",
             "repoUrl": WORKSTREAM["repoUrl"],
             "dependentRepos": ["https://github.com/example-lib/framework-dep.git",
                                "https://github.com/shared-lib/tools.git"]},
            {"workstreamId": "ws-foreign", "workspaceId": "T-OTHER",
             "repoUrl": "git@github.com:other-org/app.git",
             "dependentRepos": ["git@github.com:Example-Lib/framework-dep.git"]},
        ]
        own = dict(WORKSTREAM, dependentRepos=registered[0]["dependentRepos"])
        _reset_workspace_cache()
        try:
            with patch.object(server, "_controller_get", return_value=registered), \
                 patch.object(server, "_find_workstream", return_value=own), \
                 patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]):
                self.assertEqual(set(), server._workspaces_for_org("example-lib"))
                self.assertEqual({"T-OWN", "T-OTHER"},
                                 workspace_map._workspaces_naming_org("example-lib"))
                self.assertEqual({"T-OWN"}, workspace_map._workspaces_naming_org("shared-lib"))
                self.assertEqual([("shared-lib", "tools")],
                                 companion_prs.companion_repos("ws-companion", "", ""))
        finally:
            _reset_workspace_cache()

    def test_scoped_caller_skips_dependents_when_the_workspace_map_is_unavailable(self):
        """With the controller unreachable since startup no org is known to be
        unclaimed, so a scoped caller reads no dependent repository."""
        import companion_prs
        _reset_workspace_cache()
        ever_fetched = server._workspace_map_cache["fetch_ok_ever"]
        server._workspace_map_cache["fetch_ok_ever"] = False
        try:
            with patch.object(server, "_controller_get",
                              return_value={"ok": False, "error": "unreachable"}), \
                 patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
                 patch.object(server, "_get_workspace_scopes", return_value=["T-OWN"]):
                self.assertEqual(set(), server._workspaces_for_org("example-lib"))
                self.assertIsNone(workspace_map._workspaces_naming_org("example-lib"))
                self.assertEqual([], companion_prs.companion_repos("ws-companion", "", ""))
            with patch.object(server, "_controller_get",
                              return_value={"ok": False, "error": "unreachable"}), \
                 patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
                 patch.object(server, "_get_workspace_scopes", return_value=[]):
                self.assertEqual([("example-lib", "framework-dep")],
                                 companion_prs.companion_repos("ws-companion", "", ""))
        finally:
            server._workspace_map_cache["fetch_ok_ever"] = ever_fetched
            _reset_workspace_cache()

    def _run_without_graphql(self, fake, call):
        """Like ``_run`` but leaves ``_github_graphql_request`` to the caller's patch."""
        with patch.object(server, "_find_workstream", return_value=WORKSTREAM), \
             patch.object(server, "_resolve_github_repo",
                          return_value=("example-org", "app-primary", BRANCH, None)), \
             patch.object(server, "_github_request", side_effect=fake.request), \
             patch.object(server, "_list_pr_reviews", side_effect=fake.reviews):
            return call()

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
