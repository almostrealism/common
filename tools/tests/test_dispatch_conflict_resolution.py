"""Tests for dispatch-conflict-resolution.py.

Loaded by file location (the script's name has a hyphen). ``dispatch`` takes an
injected GitHub reader and controller client, so each guard — fork, draft,
not-dirty, mergeable-unknown, same-SHA dedupe, remediation cap, dependent-repo,
in-flight, submit failure — and the one happy path are driven with
recorded-shaped payloads and fakes, with no network.
"""
import importlib.util
import os
import unittest

_CI_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "ci")
_SCRIPT = os.path.join(_CI_DIR, "dispatch-conflict-resolution.py")

_spec = importlib.util.spec_from_file_location("dispatch_conflict_resolution", _SCRIPT)
dispatch_mod = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(dispatch_mod)

REPO = "almostrealism/common"


def pr(number=1, branch="feature", sha="sha1", draft=False, full_name=REPO,
       base="master"):
    return {
        "number": number,
        "draft": draft,
        "head": {"ref": branch, "sha": sha,
                 "repo": {"full_name": full_name}},
        "base": {"ref": base},
    }


def detail(number=1, sha="sha1", mergeable=False, state="dirty"):
    return {"number": number, "mergeable": mergeable,
            "mergeable_state": state, "head": {"sha": sha}}


def status(context, state="pending"):
    return {"context": context, "state": state}


class FakeGitHub:
    def __init__(self, pulls, details=None, statuses=None, detail_errors=None):
        self.pulls = pulls
        # Each value is a detail dict, or a list of detail dicts to walk through
        # on successive calls (to simulate GitHub computing mergeable lazily).
        self.details = details or {}
        self.statuses_by_sha = statuses or {}
        # Maps a pull-request number to an exception pull_detail raises for it,
        # to simulate read_with_retry giving up after its transient retries.
        self.detail_errors = detail_errors or {}
        self.set_statuses = []
        self._detail_calls = {}

    def open_pulls(self):
        return self.pulls

    def pull_detail(self, number):
        self._detail_calls[number] = self._detail_calls.get(number, 0) + 1
        if number in self.detail_errors:
            raise self.detail_errors[number]
        value = self.details[number]
        if isinstance(value, list):
            index = min(self._detail_calls[number] - 1, len(value) - 1)
            return value[index]
        return value

    def statuses(self, sha):
        return self.statuses_by_sha.get(sha, [])

    def set_status(self, sha, context, state, description, target_url=""):
        self.set_statuses.append(
            {"sha": sha, "context": context, "state": state})


class FakeController:
    def __init__(self, accepts=True, workstream_id="ws-1",
                 matched_dependent=False, idle=True, submit_ok=True):
        self.base_branch = "master"
        self.run_url = ""
        self._accepts = accepts
        self._workstream_id = workstream_id
        self._matched_dependent = matched_dependent
        self._idle = idle
        self._submit_ok = submit_ok
        self.submitted = []

    def accepts_automated(self):
        return self._accepts

    def register(self, branch):
        return (self._workstream_id, self._matched_dependent)

    def idle(self, workstream_id):
        return self._idle

    def submit(self, branch, head_sha):
        self.submitted.append((branch, head_sha))
        return self._submit_ok


def run(github, controller, poll_attempts=3):
    return dispatch_mod.dispatch(
        github, controller, REPO, poll_attempts=poll_attempts,
        sleep=lambda: None, log=lambda *a, **k: None)


def reasons(summary):
    return {entry["branch"]: entry["reason"] for entry in summary["skipped"]}


class DispatchTests(unittest.TestCase):
    def test_a_dirty_pull_request_is_dispatched_and_marked(self):
        github = FakeGitHub([pr(branch="feature", sha="s")],
                            details={1: detail(sha="s")})
        controller = FakeController()
        summary = run(github, controller)
        self.assertEqual(["feature"], summary["dispatched"])
        self.assertEqual([("feature", "s")], controller.submitted)
        # The head SHA is marked so a later round dedupes and the labeller
        # reads the pull request as a fix in progress.
        self.assertEqual(
            [{"sha": "s", "context": dispatch_mod.CONFLICT_STATUS_CONTEXT,
              "state": "pending"}],
            github.set_statuses)

    def test_intake_closed_dispatches_nothing(self):
        github = FakeGitHub([pr()], details={1: detail()})
        controller = FakeController(accepts=False)
        summary = run(github, controller)
        self.assertFalse(summary["intake_open"])
        self.assertEqual([], summary["dispatched"])
        self.assertEqual([], controller.submitted)

    def test_a_fork_is_skipped(self):
        github = FakeGitHub([pr(branch="fork-feature", full_name="someone/fork")],
                            details={1: detail()})
        controller = FakeController()
        summary = run(github, controller)
        self.assertEqual([], summary["dispatched"])
        self.assertEqual("fork", reasons(summary)["fork-feature"])

    def test_a_draft_is_skipped(self):
        github = FakeGitHub([pr(branch="draft-feature", draft=True)],
                            details={1: detail()})
        summary = run(github, FakeController())
        self.assertEqual("draft", reasons(summary)["draft-feature"])

    def test_a_pull_request_targeting_another_base_is_skipped(self):
        # A dirty PR whose base is not the configured base-branch must not be
        # resolved against that base: merging master into a PR that targets a
        # release branch would add unrelated changes without fixing the
        # reported conflict.
        github = FakeGitHub([pr(branch="onto-release", base="release/1.0")],
                            details={1: detail()})
        controller = FakeController()
        summary = run(github, controller)
        self.assertEqual([], summary["dispatched"])
        self.assertEqual("wrong-base", reasons(summary)["onto-release"])
        self.assertEqual([], controller.submitted)

    def test_a_mergeable_pull_request_is_skipped(self):
        github = FakeGitHub(
            [pr(branch="clean", sha="s")],
            details={1: detail(sha="s", mergeable=True, state="clean")})
        summary = run(github, FakeController())
        self.assertEqual("not-dirty", reasons(summary)["clean"])

    def test_an_unknown_mergeable_state_is_skipped_after_polling(self):
        # mergeable stays null across both polls — left for the next round.
        null_detail = {"number": 1, "mergeable": None,
                       "mergeable_state": "unknown", "head": {"sha": "s"}}
        github = FakeGitHub([pr(branch="pending-merge", sha="s")],
                            details={1: [null_detail, null_detail]})
        summary = run(github, FakeController(), poll_attempts=2)
        self.assertEqual("mergeable-unknown", reasons(summary)["pending-merge"])
        self.assertEqual(2, github._detail_calls[1])

    def test_mergeable_computed_on_a_later_poll_is_dispatched(self):
        null_detail = {"number": 1, "mergeable": None,
                       "mergeable_state": "unknown", "head": {"sha": "s"}}
        github = FakeGitHub([pr(branch="late", sha="s")],
                            details={1: [null_detail, detail(sha="s")]})
        summary = run(github, FakeController(), poll_attempts=3)
        self.assertEqual(["late"], summary["dispatched"])

    def test_same_head_sha_is_not_dispatched_twice(self):
        github = FakeGitHub(
            [pr(branch="already", sha="s")],
            details={1: detail(sha="s")},
            statuses={"s": [status(dispatch_mod.CONFLICT_STATUS_CONTEXT,
                                   "pending")]})
        summary = run(github, FakeController())
        self.assertEqual([], summary["dispatched"])
        self.assertEqual("already-dispatched", reasons(summary)["already"])

    def test_a_capped_pull_request_is_skipped(self):
        github = FakeGitHub(
            [pr(branch="capped", sha="s")],
            details={1: detail(sha="s")},
            statuses={"s": [status(dispatch_mod.CAP_STATUS_CONTEXT,
                                   "failure")]})
        summary = run(github, FakeController())
        self.assertEqual("remediation-cap", reasons(summary)["capped"])

    def test_a_dependent_repo_workstream_is_skipped(self):
        github = FakeGitHub([pr(branch="dep")], details={1: detail()})
        controller = FakeController(matched_dependent=True)
        summary = run(github, controller)
        self.assertEqual("dependent-repo", reasons(summary)["dep"])
        self.assertEqual([], controller.submitted)

    def test_a_busy_workstream_is_skipped(self):
        github = FakeGitHub([pr(branch="busy")], details={1: detail()})
        controller = FakeController(idle=False)
        summary = run(github, controller)
        self.assertEqual("in-flight", reasons(summary)["busy"])
        self.assertEqual([], controller.submitted)

    def test_a_failed_submission_marks_no_status(self):
        github = FakeGitHub([pr(branch="fails", sha="s")],
                            details={1: detail(sha="s")})
        controller = FakeController(submit_ok=False)
        summary = run(github, controller)
        self.assertEqual([], summary["dispatched"])
        self.assertEqual("submit-failed", reasons(summary)["fails"])
        # A failed submission must not dedupe the next round.
        self.assertEqual([], github.set_statuses)

    def test_a_github_error_on_one_pull_request_skips_only_it(self):
        # read_with_retry gives up and raises for the first pull request; the
        # round must skip only it (reason github-error) and still dispatch the
        # next dirty pull request, rather than aborting the whole round.
        import urllib.error
        github = FakeGitHub(
            [pr(number=1, branch="broken", sha="s1"),
             pr(number=2, branch="healthy", sha="s2")],
            details={2: detail(number=2, sha="s2")},
            detail_errors={1: urllib.error.URLError("connection reset")})
        controller = FakeController()
        summary = run(github, controller)
        self.assertEqual(["healthy"], summary["dispatched"])
        self.assertEqual([("healthy", "s2")], controller.submitted)
        self.assertEqual("github-error", reasons(summary)["broken"])


class HelperTests(unittest.TestCase):
    def test_is_fork(self):
        self.assertFalse(dispatch_mod.is_fork(pr(), REPO))
        self.assertTrue(dispatch_mod.is_fork(pr(full_name="x/y"), REPO))
        self.assertTrue(dispatch_mod.is_fork({"head": {}}, REPO))

    def test_has_status_reads_the_newest_of_a_context(self):
        statuses = [status("ctx", "pending"), status("ctx", "failure")]
        self.assertTrue(dispatch_mod.has_status(statuses, "ctx"))
        self.assertTrue(dispatch_mod.has_status(statuses, "ctx",
                                                states=("pending",)))
        self.assertFalse(dispatch_mod.has_status(statuses, "ctx",
                                                 states=("failure",)))
        self.assertFalse(dispatch_mod.has_status(statuses, "missing"))


if __name__ == "__main__":
    unittest.main()
