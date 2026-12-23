"""Tests for judging a pull request's CI when GitHub refuses part of it.

On a private repository the org's fine-grained personal access token reads
the workflow runs, while the check runs answer HTTP 403: GitHub serves them
only to GitHub App tokens, so no permission of this token can read them (see
``github_permissions``). The combined commit status may be refused too.
These tests pin what ``github_pr_check_status`` and ``merge_readiness`` make
of that: the head's CI is derived from its workflow runs and their jobs, the
source used is named, the unavailable check runs are not an error, a refusal
of a real permission names it and the endpoint, and a pass is reported only
when one was observed on the head commit.
"""

import json
import os
import sys
import unittest
from unittest.mock import MagicMock, patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes, _no_review_threads,
)
import github_api  # noqa: E402
import github_check_status  # noqa: E402
import merge_readiness  # noqa: E402

READY = "ci: ready for review"
SHA = "abc123"
REFUSAL = {"ok": False,
           "error": "GitHub returned HTTP 403: Resource not accessible by "
                    "personal access token"}


def refused(path):
    """The error the proxy returns when the token lacks the permission for ``path``."""
    return github_api.permission_error("GET", path, dict(REFUSAL))


def pull():
    """A green, mergeable PR detail payload on ``master``."""
    return {"number": 42, "draft": False, "state": "open",
            "labels": [{"name": READY}], "mergeable": True,
            "mergeable_state": "clean", "head": {"sha": SHA, "ref": "feature/x"},
            "base": {"ref": "master"}}


def run(conclusion="success", status="completed", sha=SHA, run_id=7):
    """One workflow run."""
    return {"id": run_id, "name": "Analysis", "status": status,
            "conclusion": conclusion, "head_sha": sha}


def job(name, conclusion="success", status="completed", job_id=None):
    """One workflow job."""
    return {"id": job_id or sum(map(ord, name)), "name": name,
            "status": status, "conclusion": conclusion}


class FakeGitHub:
    """Answers ``server._github_request`` by path, recording every path asked."""

    def __init__(self, runs=None, checks=None, status=None, jobs=None,
                 branch=None, rules=None):
        self.answers = {
            "/pulls/42": pull(),
            "/actions/runs?": runs,
            "/check-runs": checks,
            "/status": status,
            "/jobs": jobs,
            "/branches/master": branch,
            "/rules/branches/master": rules,
        }
        self.paths = []

    def __call__(self, method, path, payload=None, timeout=15):
        self.paths.append(path)
        bare = path.split("?", 1)[0]
        for key in ("/rules/branches/master", "/branches/master", "/jobs",
                    "/check-runs", "/status", "/pulls/42"):
            if bare.endswith(key):
                return self.answers[key]
        if "/actions/runs?" in path:
            return self.answers["/actions/runs?"]
        raise AssertionError(f"unexpected request {path}")


def listing(key, entries):
    """A complete one-page listing of ``entries`` under ``key``."""
    return {key: entries, "total_count": len(entries)}


CHECKS_REFUSED = refused(f"/repos/owner/repo/commits/{SHA}/check-runs")
STATUS_REFUSED = refused(f"/repos/owner/repo/commits/{SHA}/status")
RUNS_REFUSED = refused(f"/repos/owner/repo/actions/runs?head_sha={SHA}")
UNPROTECTED = {"name": "master", "protected": False}
NO_RULES = []


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
class HeadCiFallbackTest(unittest.TestCase):
    """``github_pr_check_status`` on a head whose check runs may be refused."""

    def setUp(self):
        _grant_all_scopes()
        _no_review_threads(self)

    def check(self, fake):
        """Run the tool against ``fake``."""
        with patch.object(server, "_github_request", side_effect=fake):
            return server.github_pr_check_status(pr_number=42)

    def test_a_full_read_uses_the_check_runs(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=listing("check_runs", [
                              {"id": 1, "name": "build", "status": "completed",
                               "conclusion": "success"}]))
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "check_runs")
        self.assertEqual(result["overall_status"], "success")
        self.assertNotIn("partial", result)
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)
        self.assertFalse(any(p.endswith("/status") or "/jobs" in p
                             for p in fake.paths), fake.paths)

    def test_refused_checks_with_a_passing_run_derive_a_pass_from_its_jobs(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"), job("test")]),
                          branch=UNPROTECTED, rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "workflow_jobs")
        self.assertEqual(result["overall_status"], "success")
        self.assertEqual([j["name"] for j in result["workflow_jobs"]],
                         ["build", "test"])
        self.assertNotIn("partial", result)
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)
        self.assertEqual(result["merge_blockers"], [])
        self.assertNotIn("errors", result)
        self.assertEqual(result["ci_source_note"],
                         github_check_status.CHECK_RUNS_UNAVAILABLE_NOTE)
        self.assertIn("workflow runs and their jobs", result["ci_source_note"])
        self.assertFalse(any("Grant" in step for step in result["next_steps"]),
                         result["next_steps"])
        self.assertFalse(any("permission" in step for step in result["next_steps"]),
                         result["next_steps"])
        self.assertEqual(result["next_steps"], [
            "All checks passed on the head commit; read merge_readiness for "
            "whether the PR can be merged"])
        jobs_paths = [p for p in fake.paths if "/jobs" in p]
        self.assertEqual(len(jobs_paths), 1)
        self.assertIn("/actions/runs/7/jobs?filter=latest", jobs_paths[0])

    def test_refused_checks_with_a_failing_run_block(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run("failure")]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("CI on the head commit is 'failure', not passing",
                      result["merge_blockers"])

    def test_refused_checks_with_a_failing_job_block(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"),
                                                job("test", "failure")]),
                          branch=UNPROTECTED, rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "workflow_jobs")
        self.assertEqual(result["overall_status"], "failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_refused_checks_with_an_in_progress_run_wait(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs",
                                       [run(None, status="in_progress")]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "pending")
        self.assertNotEqual(result["merge_readiness"],
                            merge_readiness.READY_TO_MERGE)
        self.assertFalse(any("/jobs" in p for p in fake.paths), fake.paths)

    def test_refused_checks_with_an_in_progress_job_wait(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build", None, "in_progress")]),
                          branch=UNPROTECTED, rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "pending")
        self.assertEqual(result["merge_readiness"], merge_readiness.CI_IN_PROGRESS)

    def test_a_run_for_an_older_commit_is_not_a_pass(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run(sha="older")]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "stale")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_a_skipped_required_job_is_not_a_pass(self, _):
        protected = {"name": "master", "protected": True, "protection": {
            "required_status_checks": {"contexts": ["test"], "checks": []}}}
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"),
                                                job("test", "skipped")]),
                          branch=protected, rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"], ["required job 'test' was skipped"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertTrue(any("required job 'test' was skipped" in blocker
                            for blocker in result["merge_blockers"]))

    def test_a_required_ruleset_check_that_never_ran_is_not_a_pass(self, _):
        rules = [{"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "integration"}]}}]
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build")]),
                          branch=UNPROTECTED, rules=rules)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"], [
            "required check 'integration' was not observed on the head commit: "
            "it is not a job of the head's workflow runs, and a commit status of "
            "that name cannot be read without the 'Commit statuses: Read-only' "
            "repository permission"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_a_skipped_job_with_unreadable_required_checks_is_not_a_pass(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"),
                                                job("deploy", "skipped")]),
                          branch={"ok": False, "error": "GitHub returned HTTP 500"},
                          rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("required_checks_error", result["errors"])

    def test_passing_jobs_with_unreadable_required_checks_are_not_a_pass(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"), job("test")]),
                          branch=UNPROTECTED,
                          rules={"ok": False, "error": "GitHub returned HTTP 500"})
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "workflow_jobs")
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"], [
            "the required checks of master could not be read, so a required "
            "check that was skipped or never ran cannot be ruled out"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_unreadable_jobs_cannot_be_confirmed(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=refused("/repos/owner/repo/actions/runs/7/jobs"))
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "workflow_runs")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertTrue(any("partly read" in blocker
                            for blocker in result["merge_blockers"]))

    def test_nothing_readable_cannot_be_confirmed(self, _):
        fake = FakeGitHub(runs=RUNS_REFUSED, checks=CHECKS_REFUSED,
                          status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "none")
        self.assertEqual(result["overall_status"], "unknown")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        blocker = next(b for b in result["merge_blockers"] if "partly read" in b)
        self.assertIn("Actions: Read-only", blocker)
        self.assertNotIn("Checks", blocker)
        self.assertNotIn("Commit statuses", blocker)
        self.assertFalse(any("/jobs" in p for p in fake.paths), fake.paths)

    def test_a_required_check_posted_as_a_passing_status_confirms_a_pass(self, _):
        rules = [{"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "external/ci"}]}}]
        status = {"state": "success", "total_count": 1,
                  "statuses": [{"context": "external/ci", "state": "success"}]}
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=status,
                          jobs=listing("jobs", [job("build")]),
                          branch=UNPROTECTED, rules=rules)
        result = self.check(fake)
        self.assertEqual(result["ci_source"], "workflow_jobs")
        self.assertEqual(result["overall_status"], "success")
        self.assertNotIn("unconfirmed", result)
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_a_required_status_that_did_not_pass_is_not_observed(self, _):
        rules = [{"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "external/ci"}]}}]
        status = {"state": "success", "total_count": 1,
                  "statuses": [{"context": "other", "state": "success"},
                               {"context": "external/ci", "state": "pending"}]}
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=status,
                          jobs=listing("jobs", [job("build")]),
                          branch=UNPROTECTED, rules=rules)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"], [
            "required check 'external/ci' was not observed on the head commit"])

    def paged_status_check(self, second_page):
        """Run the tool on a head whose 101 statuses span two pages, the
        required ``external/ci`` status alone on the second, answered by
        ``second_page``; return the result and the status paths requested."""
        rules = [{"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "external/ci"}]}}]
        first = {"state": "success", "total_count": 101,
                 "statuses": [{"id": i, "context": f"other/{i}", "state": "success"}
                              for i in range(100)]}
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=first,
                          jobs=listing("jobs", [job("build")]),
                          branch=UNPROTECTED, rules=rules)

        def answer(method, path, payload=None, timeout=15):
            if path.split("?", 1)[0].endswith("/status") and "page=2" in path:
                fake.paths.append(path)
                return second_page
            return fake(method, path, payload, timeout)

        with patch.object(server, "_github_request", side_effect=answer):
            result = server.github_pr_check_status(pr_number=42)
        return result, [p for p in fake.paths if "/status" in p]

    def test_a_required_status_on_a_later_page_confirms_a_pass(self, _):
        result, paths = self.paged_status_check(
            {"state": "success", "total_count": 101,
             "statuses": [{"id": 100, "context": "external/ci", "state": "success"}]})
        self.assertEqual(paths, [
            f"/repos/owner/repo/commits/{SHA}/status?per_page=100&page=1",
            f"/repos/owner/repo/commits/{SHA}/status?per_page=100&page=2"])
        self.assertEqual(result["overall_status"], "success")
        self.assertNotIn("unconfirmed", result)
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_an_unreadable_later_status_page_is_not_a_pass(self, _):
        result, paths = self.paged_status_check(STATUS_REFUSED)
        self.assertEqual(len(paths), 2, paths)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"], [
            "required check 'external/ci' was not observed on the head commit"])
        self.assertNotEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_an_unconfirmed_pass_names_its_reasons_in_the_next_steps(self, _):
        protected = {"name": "master", "protected": True, "protection": {
            "required_status_checks": {"contexts": [],
                                       "checks": [{"context": "test"}]}}}
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"),
                                                job("test", "skipped")]),
                          branch=protected, rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["next_steps"][0],
                         "No job failed, but a pass cannot be confirmed: "
                         "required job 'test' was skipped")
        self.assertIn("CI on the head commit did not fail, but a pass cannot be "
                      "confirmed: required job 'test' was skipped",
                      result["merge_blockers"][0])

    def assert_not_partly_read(self, result):
        """No blocker, error or next step blames the unavailable check runs."""
        self.assertFalse(any("partly read" in b for b in result["merge_blockers"]),
                         result["merge_blockers"])
        self.assertNotIn("check_runs_error", result.get("errors", {}))
        self.assertFalse(any("Checks" in step for step in result["next_steps"]),
                         result["next_steps"])

    def test_private_checks_unavailable_with_passing_runs_pass(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run(), run(run_id=8)]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build"), job("test")]),
                          branch=UNPROTECTED, rules=NO_RULES)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "success")
        self.assertEqual(result["ci_source"], "workflow_jobs")
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)
        self.assert_not_partly_read(result)

    def test_private_checks_unavailable_with_a_failed_run_fail(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run(), run("failure", run_id=8)]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("CI on the head commit is 'failure', not passing",
                      result["merge_blockers"])
        self.assert_not_partly_read(result)

    def test_private_checks_unavailable_with_a_run_in_progress_wait(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs",
                                       [run(), run(None, "in_progress", run_id=8)]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "pending")
        self.assertEqual(result["merge_readiness"], merge_readiness.CI_IN_PROGRESS)
        self.assert_not_partly_read(result)

    def test_private_checks_unavailable_with_no_runs_is_not_confirmed(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", []),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], "no_runs")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("CI on the head commit is 'no_runs', not passing",
                      result["merge_blockers"])
        self.assert_not_partly_read(result)

    def test_a_passing_status_without_a_run_on_the_head_is_not_confirmed(self, _):
        status = {"state": "success", "total_count": 1,
                  "statuses": [{"context": "external/ci", "state": "success"}]}
        fake = FakeGitHub(runs=listing("workflow_runs", [run(sha="older")]),
                          checks=CHECKS_REFUSED, status=status)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"],
                         ["no workflow run was found for the head commit"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertFalse(any("/jobs" in p for p in fake.paths), fake.paths)

    def test_a_required_check_only_a_refused_status_could_show_names_it(self, _):
        rules = [{"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "external/ci"}]}}]
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks=CHECKS_REFUSED, status=STATUS_REFUSED,
                          jobs=listing("jobs", [job("build")]),
                          branch=UNPROTECTED, rules=rules)
        result = self.check(fake)
        self.assertEqual(result["overall_status"], github_check_status.UNCONFIRMED)
        self.assertEqual(result["unconfirmed"], [
            "required check 'external/ci' was not observed on the head commit: "
            "it is not a job of the head's workflow runs, and a commit status of "
            "that name cannot be read without the 'Commit statuses: Read-only' "
            "repository permission"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assert_not_partly_read(result)

    def test_a_malformed_check_run_listing_never_falls_back(self, _):
        fake = FakeGitHub(runs=listing("workflow_runs", [run()]),
                          checks={"check_runs": None}, status=STATUS_REFUSED)
        result = self.check(fake)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertFalse(any("/jobs" in p for p in fake.paths), fake.paths)


class RequiredChecksTest(unittest.TestCase):
    """``required_checks`` reads both places GitHub keeps the required checks."""

    def read(self, branch, rules, base="master"):
        """``required_checks`` against a fake answering ``branch`` and ``rules``."""
        fake = FakeGitHub(branch=branch, rules=rules)
        with patch.object(server, "_github_request", side_effect=fake):
            return github_check_status.required_checks("owner", "repo", base), fake

    def test_an_unknown_base_is_unknown_without_a_request(self):
        (names, error), fake = self.read(UNPROTECTED, NO_RULES, base="")
        self.assertIsNone(names)
        self.assertIn("base branch is unknown", error["error"])
        self.assertEqual(fake.paths, [])

    def test_classic_protection_and_rulesets_are_merged(self):
        protected = {"name": "master", "protected": True, "protection": {
            "required_status_checks": {"contexts": ["build", 7],
                                       "checks": [{"context": "test"}, {}]}}}
        rules = [{"type": "pull_request"},
                 {"type": "required_status_checks", "parameters": {
                     "required_status_checks": [{"context": "lint"}, "bad"]}}]
        (names, error), _ = self.read(protected, rules)
        self.assertIsNone(error)
        self.assertEqual(names, {"build", "test", "lint"})

    def test_an_unprotected_branch_without_rules_requires_nothing(self):
        (names, error), _ = self.read(UNPROTECTED, NO_RULES)
        self.assertEqual((names, error), (set(), None))

    def test_protection_that_is_not_reported_is_unknown(self):
        (names, error), _ = self.read({"name": "master", "protected": True}, NO_RULES)
        self.assertIsNone(names)
        self.assertIn("protected but its protection was not reported", error["error"])

    def test_an_unreadable_branch_or_ruleset_is_unknown(self):
        refusal = {"ok": False, "error": "GitHub returned HTTP 404"}
        for branch, rules in ((refusal, NO_RULES), (None, NO_RULES),
                              (UNPROTECTED, refusal), (UNPROTECTED, {"x": 1})):
            (names, error), _ = self.read(branch, rules)
            self.assertIsNone(names, (branch, rules))
            self.assertFalse(error["ok"], (branch, rules))

    def test_the_base_branch_is_quoted_in_the_path(self):
        fake = MagicMock(side_effect=[UNPROTECTED, NO_RULES])
        with patch.object(server, "_github_request", fake):
            github_check_status.required_checks("owner", "repo", "release/1")
        paths = [call.args[1] for call in fake.call_args_list]
        self.assertEqual(paths, ["/repos/owner/repo/branches/release%2F1",
                                 "/repos/owner/repo/rules/branches/release%2F1"])


class ReadCommitStatusesTest(unittest.TestCase):
    """``read_commit_statuses`` following a combined status's pages."""

    PATH = "/repos/o/r/commits/abc/status"

    @staticmethod
    def statuses(start, count):
        """``count`` passing statuses with ids from ``start``."""
        return [{"id": i, "context": f"c/{i}", "state": "success"}
                for i in range(start, start + count)]

    def read(self, first, pages):
        """Read with ``first`` as page 1 and ``pages`` answering later pages."""
        with patch.object(server, "_github_request", side_effect=pages) as gh:
            statuses = github_check_status.read_commit_statuses(self.PATH, first)
        return statuses, [c.args[1] for c in gh.call_args_list]

    def test_a_complete_first_page_requests_nothing_more(self):
        for first in ({"total_count": 2, "statuses": self.statuses(0, 2)},
                      {"total_count": 0, "statuses": []},
                      {"total_count": 100, "statuses": self.statuses(0, 100)}):
            statuses, paths = self.read(first, [])
            self.assertEqual(statuses, first["statuses"])
            self.assertEqual(paths, [])

    def test_later_pages_are_read_until_the_total_is_collected(self):
        pages = [{"statuses": self.statuses(100, 100)},
                 {"statuses": self.statuses(200, 5)}]
        statuses, paths = self.read(
            {"total_count": 205, "statuses": self.statuses(0, 100)}, pages)
        self.assertEqual([s["id"] for s in statuses], list(range(205)))
        self.assertEqual(paths, [f"{self.PATH}?per_page=100&page=2",
                                 f"{self.PATH}?per_page=100&page=3"])

    def test_a_short_or_unreadable_page_ends_the_reading(self):
        for later in ({"statuses": self.statuses(100, 3)}, STATUS_REFUSED,
                      {"statuses": None}, ["not", "a", "dict"]):
            statuses, paths = self.read(
                {"total_count": 400, "statuses": self.statuses(0, 100)},
                [later, AssertionError("read past the end")])
            self.assertEqual(len(paths), 1, later)
            extra = later.get("statuses") if isinstance(later, dict) else None
            self.assertEqual(len(statuses), 100 + len(extra or []), later)

    def test_reading_stops_at_the_page_bound(self):
        limit = github_check_status._MAX_PAGES
        pages = [{"statuses": self.statuses(100 * p, 100)} for p in range(1, limit + 2)]
        statuses, paths = self.read(
            {"total_count": 100 * (limit + 5), "statuses": self.statuses(0, 100)},
            pages)
        self.assertEqual(len(paths), limit - 1)
        self.assertEqual(len(statuses), 100 * limit)

    def test_a_first_page_without_a_status_list_reads_nothing(self):
        statuses, paths = self.read({"total_count": 3}, [])
        self.assertEqual((statuses, paths), ([], []))


class HeadCiStatusTest(unittest.TestCase):
    """How readiness reads a ``read_head`` result that carries errors."""

    def test_a_confirming_source_stands_over_permission_refusals(self):
        for source in ("check_runs", "workflow_jobs"):
            head = {"overall_status": "success", "ci_source": source,
                    "errors": {"commit_status_error": STATUS_REFUSED,
                               "required_checks_error": {"ok": False}}}
            self.assertEqual(merge_readiness.head_ci_status(head), "success", source)

    def test_a_non_permission_failure_or_weaker_source_is_incomplete(self):
        cases = (
            ("workflow_jobs", {"workflow_jobs_error": {"ok": False, "error": "500"}}),
            ("workflow_runs", {"check_runs_error": CHECKS_REFUSED}),
            ("commit_status", {"workflow_runs_error": RUNS_REFUSED}),
            ("workflow_jobs", {"check_runs_error": "not a dict"}),
        )
        for source, errors in cases:
            head = {"overall_status": "success", "ci_source": source, "errors": errors}
            self.assertEqual(merge_readiness.head_ci_status(head),
                             merge_readiness.INCOMPLETE, (source, errors))

    def test_a_failure_stands_whatever_failed_to_read(self):
        head = {"overall_status": "failure", "ci_source": "none",
                "errors": {"x": {"ok": False}}}
        self.assertEqual(merge_readiness.head_ci_status(head), "failure")

    def test_reasons_carry_the_unconfirmed_list_and_each_missing_permission(self):
        head = {"unconfirmed": ["required job 'test' was skipped"],
                "errors": {"workflow_runs_error": RUNS_REFUSED,
                           "check_runs_error": CHECKS_REFUSED,
                           "workflow_jobs_error": {"ok": False, "error": "500"}}}
        self.assertEqual(merge_readiness.head_ci_reasons(head), [
            "required job 'test' was skipped",
            "the token lacks 'Actions: Read-only' for "
            "GET /repos/{owner}/{repo}/actions/runs on owner/repo"])
        self.assertEqual(merge_readiness.head_ci_reasons({}), [])

    def test_base_ref_reads_only_a_string_ref(self):
        self.assertEqual(merge_readiness.base_ref({"base": {"ref": "master"}}), "master")
        for pr in ({}, {"base": None}, {"base": "master"}, {"base": {"ref": 3}}):
            self.assertEqual(merge_readiness.base_ref(pr), "", pr)


class PermissionErrorTest(unittest.TestCase):
    """A ``403`` names the endpoint and the permission it needs."""

    def test_the_tool_endpoints_map_to_their_permissions(self):
        cases = {
            ("GET", "/repos/o/r/commits/abc/status"): "Commit statuses: Read-only",
            ("GET", "/repos/o/r/actions/runs?head_sha=abc"): "Actions: Read-only",
            ("GET", "/repos/o/r/actions/runs/7/jobs?filter=latest"):
                "Actions: Read-only",
            ("GET", "/repos/o/r/pulls/42"): "Pull requests: Read-only",
            ("POST", "/repos/o/r/issues/42/comments"):
                "Pull requests: Read and write (or Issues: Read and write)",
            ("GET", "/repos/o/r/branches/master"): "Contents: Read-only",
            ("GET", "/repos/o/r/rules/branches/master"): "Metadata: Read-only",
        }
        for (method, path), permission in cases.items():
            self.assertEqual(github_api.required_permission(method, path)[1],
                             permission, path)
        self.assertIsNone(github_api.required_permission("POST", "/graphql"))
        self.assertIsNone(github_api.required_permission(
            "GET", "/repos/o/r/commits/abc/check-runs?per_page=100&page=1"))

    @patch.object(github_api, "urlopen")
    def test_a_proxied_403_names_the_missing_permission(self, mock_open):
        body = json.dumps({"status": 403, "body": {
            "message": "Resource not accessible by personal access token"}})
        response = MagicMock()
        response.read.return_value = body.encode("utf-8")
        mock_open.return_value.__enter__.return_value = response
        result = github_api._github_proxy_request(
            "GET", "/repos/o/r/commits/abc/status?per_page=100&page=1", org="o")
        self.assertFalse(result["ok"])
        self.assertTrue(result["permission_error"])
        self.assertEqual(result["missing_permission"], "Commit statuses: Read-only")
        self.assertEqual(result["repository"], "o/r")
        self.assertTrue(result["error"].startswith(
            "GitHub returned HTTP 403: Resource not accessible by personal "
            "access token. GET /repos/{owner}/{repo}/commits/{ref}/status "
            "needs the fine-grained token permission 'Commit statuses: Read-only' "
            "on o/r"), result["error"])

    @patch.object(github_api, "urlopen")
    def test_a_proxied_403_on_check_runs_says_no_setting_can_change_it(self, mock_open):
        body = json.dumps({"status": 403, "body": {
            "message": "Resource not accessible by personal access token"}})
        response = MagicMock()
        response.read.return_value = body.encode("utf-8")
        mock_open.return_value.__enter__.return_value = response
        result = github_api._github_proxy_request(
            "GET", "/repos/o/r/commits/abc/check-runs?per_page=100&page=1", org="o")
        self.assertFalse(result["ok"])
        self.assertTrue(result["unavailable_to_credential"])
        self.assertNotIn("permission_error", result)
        self.assertNotIn("missing_permission", result)
        self.assertEqual(result["documentation"],
                         "https://docs.github.com/en/rest/checks/runs")
        self.assertIn("no token setting can change it", result["error"])

    @patch.object(github_api, "urlopen")
    def test_a_rate_limit_403_is_not_a_permission_error(self, mock_open):
        body = json.dumps({"status": 403, "rateLimitRemaining": "0", "body": {
            "message": "API rate limit exceeded"}})
        response = MagicMock()
        response.read.return_value = body.encode("utf-8")
        mock_open.return_value.__enter__.return_value = response
        result = github_api._github_proxy_request(
            "GET", "/repos/o/r/commits/abc/check-runs")
        self.assertTrue(result["rate_limited"])
        self.assertNotIn("permission_error", result)


if __name__ == "__main__":
    unittest.main()
