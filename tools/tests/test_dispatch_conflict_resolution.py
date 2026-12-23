"""Tests for dispatch-conflict-resolution.py.

Loaded by file location (the script's name has a hyphen). ``dispatch`` takes an
injected GitHub reader and controller client, so each guard — fork, draft,
not-dirty, mergeable-unknown, same-SHA dedupe, remediation cap, a companion
branch worked through its owner,
in-flight, submit failure — and the one happy path are driven with
recorded-shaped payloads and fakes, with no network.
"""
import importlib.util
import json
import os
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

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
                 matched_dependent=False, idle=True, submit_ok=True,
                 registered_only=False, registered=True):
        self.base_branch = "master"
        self.registered_only = registered_only
        self._registered = registered
        self.run_url = ""
        self._accepts = accepts
        self._workstream_id = workstream_id
        self._matched_dependent = matched_dependent
        self._idle = idle
        self._submit_ok = submit_ok
        self.submitted = []
        self.idle_checked = []

    def accepts_automated(self):
        return self._accepts

    def registered(self, branch):
        return self._registered

    def register(self, branch):
        return (self._workstream_id, self._matched_dependent)

    def idle(self, workstream_id):
        self.idle_checked.append(workstream_id)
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
        # A companion branch whose owner the controller does not name is
        # skipped: nothing is dispatched when the owner cannot be determined.
        github = FakeGitHub([pr(branch="dep")], details={1: detail()})
        controller = FakeController(workstream_id=None, matched_dependent=True)
        summary = run(github, controller)
        self.assertEqual("register-failed", reasons(summary)["dep"])
        self.assertEqual([], controller.submitted)

    def test_a_companion_branch_is_worked_through_its_owner(self):
        # A companion branch is dispatched (the controller routes the job to
        # the owning workstream), after an in-flight check made on the owner.
        github = FakeGitHub([pr(branch="dep", sha="s")],
                            details={1: detail(sha="s")})
        controller = FakeController(workstream_id="ws-owner",
                                    matched_dependent=True)
        summary = run(github, controller)
        self.assertEqual(["dep"], summary["dispatched"])
        self.assertEqual(["ws-owner"], controller.idle_checked)
        self.assertEqual([("dep", "s")], controller.submitted)

    def test_a_companion_branch_whose_owner_is_busy_is_skipped(self):
        # The one-job-in-flight rule applies on the owning workstream.
        github = FakeGitHub([pr(branch="dep")], details={1: detail()})
        controller = FakeController(workstream_id="ws-owner",
                                    matched_dependent=True, idle=False)
        summary = run(github, controller)
        self.assertEqual("in-flight", reasons(summary)["dep"])
        self.assertEqual(["ws-owner"], controller.idle_checked)
        self.assertEqual([], controller.submitted)

    def test_registered_only_dispatches_a_registered_branch(self):
        github = FakeGitHub([pr(branch="feature", sha="s")],
                            details={1: detail(sha="s")})
        controller = FakeController(registered_only=True, registered=True)
        summary = run(github, controller)
        self.assertEqual(["feature"], summary["dispatched"])

    def test_registered_only_skips_an_unregistered_branch(self):
        github = FakeGitHub([pr(branch="human")], details={1: detail()})
        controller = FakeController(registered_only=True, registered=False)
        summary = run(github, controller)
        self.assertEqual({"human": "unregistered"}, reasons(summary))
        self.assertEqual([], controller.submitted)
        self.assertEqual([], github.set_statuses)

    def test_registered_only_skips_when_the_lookup_fails(self):
        github = FakeGitHub([pr(branch="feature")], details={1: detail()})
        controller = FakeController(registered_only=True, registered=None)
        summary = run(github, controller)
        self.assertEqual({"feature": "lookup-failed"}, reasons(summary))
        self.assertEqual([], controller.submitted)

    def test_without_registered_only_the_lookup_is_not_consulted(self):
        # The default behaviour registers every dirty branch on demand.
        github = FakeGitHub([pr(branch="feature")], details={1: detail()})
        controller = FakeController(registered=False)
        summary = run(github, controller)
        self.assertEqual(["feature"], summary["dispatched"])

    def test_a_busy_workstream_is_skipped(self):
        github = FakeGitHub([pr(branch="busy")], details={1: detail()})
        controller = FakeController(idle=False)
        summary = run(github, controller)
        self.assertEqual("in-flight", reasons(summary)["busy"])
        self.assertEqual([], controller.submitted)

    def test_a_registration_failure_is_skipped_and_dispatches_nothing(self):
        # register() returns (None, False) on a controller error; the pull
        # request is skipped with reason register-failed and nothing is marked.
        github = FakeGitHub([pr(branch="unregistered", sha="s")],
                            details={1: detail(sha="s")})
        controller = FakeController(workstream_id=None)
        summary = run(github, controller)
        self.assertEqual([], summary["dispatched"])
        self.assertEqual("register-failed", reasons(summary)["unregistered"])
        self.assertEqual([], github.set_statuses)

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


class _ControllerStub:
    """A localhost stand-in for the FlowTree controller, for the real
    ``Controller`` class. ``get`` and ``post`` are each a ``(status, body)`` the
    matching endpoint answers with (a ``bytes`` body is sent verbatim, so a
    non-JSON answer can be simulated). Every request is recorded as
    ``(method, path, headers)`` so a test can assert the User-Agent and the
    Cloudflare Access headers were sent. Pure Python over http.server — no jq,
    no curl — so it runs anywhere."""

    def __init__(self, get=(200, {"acceptAutomatedJobs": True}),
                 post=(200, {"ok": True, "workstreamId": "ws-1"})):
        self.get = get
        self.post = post
        self.seen = []
        stub = self

        class Handler(BaseHTTPRequestHandler):
            def _reply(self, status, payload):
                data = payload if isinstance(payload, bytes) \
                    else json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                stub.seen.append(("GET", self.path, dict(self.headers)))
                self._reply(*stub.get)

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                self.rfile.read(length)
                stub.seen.append(("POST", self.path, dict(self.headers)))
                self._reply(*stub.post)

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = "http://127.0.0.1:%d" % self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class ControllerIntakeTests(unittest.TestCase):
    """The real ``Controller.accepts_automated`` against a controller stub:
    every request carries the explicit User-Agent (so Cloudflare Access does not
    reject it the way it rejects urllib's default) and the Cloudflare Access
    headers, the three failing outcomes are told apart, and every one fails
    closed."""

    def _controller(self, stub):
        self.addCleanup(stub.close)
        self.messages = []
        return dispatch_mod.Controller(
            "git@github.com:almostrealism/common.git", "master",
            env={"CONTROLLER_URL": stub.url, "CF_ACCESS_CLIENT_ID": "cid",
                 "CF_ACCESS_CLIENT_SECRET": "sekret",
                 "GITHUB_API_RETRY_ATTEMPTS": "1", "GITHUB_API_RETRY_DELAY": "0"},
            log=lambda message: self.messages.append(message))

    def test_an_accepting_controller_opens_the_gate(self):
        stub = _ControllerStub(get=(200, {"acceptAutomatedJobs": True}))
        controller = self._controller(stub)
        self.assertTrue(controller.accepts_automated())
        method, path, headers = stub.seen[0]
        self.assertEqual(("GET", "/api/config/accept-automated-jobs"),
                         (method, path))
        lowered = {k.lower(): v for k, v in headers.items()}
        self.assertEqual(dispatch_mod.CONTROLLER_USER_AGENT,
                         lowered["user-agent"])
        self.assertEqual(("cid", "sekret"),
                         (lowered["cf-access-client-id"],
                          lowered["cf-access-client-secret"]))

    def test_a_closed_intake_is_a_notice(self):
        controller = self._controller(
            _ControllerStub(get=(200, {"acceptAutomatedJobs": False})))
        self.assertFalse(controller.accepts_automated())
        self.assertTrue(any(m.startswith("::notice::") and
                            "not accepting automated jobs" in m
                            for m in self.messages),
                        self.messages)

    def test_a_rejecting_controller_is_a_warning_with_the_status(self):
        # A non-2xx answer (Cloudflare's 403, say) must not read as a closed
        # intake: it is a warning that names the HTTP status, never the secret.
        controller = self._controller(
            _ControllerStub(get=(403, {"error": "forbidden"})))
        self.assertFalse(controller.accepts_automated())
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertIn("HTTP 403", warning)
        self.assertNotIn("sekret", warning)
        self.assertFalse(any(m.startswith("::notice::") for m in self.messages))

    def test_an_unreachable_controller_is_a_warning(self):
        stub = _ControllerStub()
        url = stub.url
        stub.close()
        self.messages = []
        controller = dispatch_mod.Controller(
            "git@github.com:almostrealism/common.git", "master",
            env={"CONTROLLER_URL": url, "GITHUB_API_RETRY_ATTEMPTS": "1",
                 "GITHUB_API_RETRY_DELAY": "0"},
            log=lambda message: self.messages.append(message))
        self.assertFalse(controller.accepts_automated())
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_a_malformed_body_is_a_warning(self):
        controller = self._controller(_ControllerStub(get=(200, b"not json")))
        self.assertFalse(controller.accepts_automated())
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_a_non_boolean_answer_is_a_warning(self):
        controller = self._controller(
            _ControllerStub(get=(200, {"acceptAutomatedJobs": "true"})))
        self.assertFalse(controller.accepts_automated())
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_a_malformed_answer_echoing_the_credential_is_redacted(self):
        controller = self._controller(_ControllerStub(
            get=(200, {"acceptAutomatedJobs": "sekret"})))
        self.assertFalse(controller.accepts_automated())
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertNotIn("sekret", warning)
        self.assertIn("acceptAutomatedJobs='***'", warning)

    def test_a_non_object_json_answer_is_a_warning_not_an_error(self):
        # Valid JSON that is not an object (here an array) must fail closed as a
        # malformed-answer warning, not raise AttributeError out of the gate when
        # the code calls .get on it.
        controller = self._controller(_ControllerStub(get=(200, b"[1, 2]")))
        self.assertFalse(controller.accepts_automated())
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_an_error_dispatches_nothing(self):
        # The gate failing closed on an error means dispatch submits nothing and
        # records the intake as not open, so a controller blip never dispatches.
        stub = _ControllerStub(get=(503, {"ok": False}))
        controller = self._controller(stub)
        github = FakeGitHub([pr(branch="feature", sha="s")],
                            details={1: detail(sha="s")})
        summary = dispatch_mod.dispatch(
            github, controller, REPO, sleep=lambda: None,
            log=lambda *a, **k: None)
        self.assertFalse(summary["intake_open"])
        self.assertEqual([], summary["dispatched"])


class ControllerRegisterTests(unittest.TestCase):
    """The real ``Controller.register`` against a controller stub: it reads the
    workstream id and the dependent-repo match from the controller's answer, and
    reports a failure with a warning rather than skipping it silently."""

    def _controller(self, stub):
        self.addCleanup(stub.close)
        self.messages = []
        return dispatch_mod.Controller(
            "git@github.com:almostrealism/common.git", "master",
            env={"CONTROLLER_URL": stub.url, "CF_ACCESS_CLIENT_ID": "cid",
                 "CF_ACCESS_CLIENT_SECRET": "sekret",
                 "GITHUB_API_RETRY_ATTEMPTS": "1", "GITHUB_API_RETRY_DELAY": "0"},
            log=lambda message: self.messages.append(message))

    def test_a_registration_returns_the_workstream_id(self):
        stub = _ControllerStub(post=(200, {"ok": True, "workstreamId": "ws-7"}))
        controller = self._controller(stub)
        self.assertEqual(("ws-7", False), controller.register("feature"))
        method, path, headers = stub.seen[0]
        self.assertEqual(("POST", "/api/workstreams"), (method, path))
        lowered = {k.lower(): v for k, v in headers.items()}
        self.assertEqual(dispatch_mod.CONTROLLER_USER_AGENT,
                         lowered["user-agent"])
        self.assertEqual("sekret", lowered["cf-access-client-secret"])

    def test_a_dependent_repo_match_is_reported(self):
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": True, "existing": True, "workstreamId": "ws-7",
                        "matchedAsDependentRepo": True})))
        self.assertEqual(("ws-7", True), controller.register("feature"))

    def test_a_rejected_registration_is_a_warning(self):
        controller = self._controller(
            _ControllerStub(post=(500, {"ok": False})))
        self.assertEqual((None, False), controller.register("feature"))
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertIn("HTTP 500", warning)
        self.assertNotIn("sekret", warning)

    def test_a_not_ok_answer_is_a_warning(self):
        controller = self._controller(
            _ControllerStub(post=(200, {"ok": False})))
        self.assertEqual((None, False), controller.register("feature"))
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_a_not_ok_answer_reports_the_controller_reason(self):
        # A structured failure ({"ok": false, "error": ...}) must surface the
        # controller's own reason in the warning so the skip is diagnosable.
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": False, "error": "No agents connected"})))
        self.assertEqual((None, False), controller.register("feature"))
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertIn("No agents connected", warning)

    def test_an_ok_answer_without_a_workstream_id_is_a_warning(self):
        # A success-shaped answer that carries no usable workstream id must be a
        # warning and a registration failure, not a silent skip.
        controller = self._controller(
            _ControllerStub(post=(200, {"ok": True})))
        self.assertEqual((None, False), controller.register("feature"))
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertIn("no workstream id", warning)

    def test_a_non_boolean_ok_is_not_a_registration(self):
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": "false", "workstreamId": "ws-1"})))
        self.assertEqual((None, False), controller.register("feature"))
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertIn("ok='false'", warning)

    def test_a_non_string_workstream_id_is_a_warning(self):
        for bad in (["ws-7"], 7, "   ", {"id": "ws-7"}):
            self.messages = []
            controller = self._controller(_ControllerStub(
                post=(200, {"ok": True, "workstreamId": bad})))
            self.assertEqual((None, False), controller.register("feature"), bad)
            warning = next(m for m in self.messages
                           if m.startswith("::warning::"))
            self.assertIn("no workstream id it could use (workstreamId=%r)"
                          % (bad,), warning)

    def test_a_dependent_match_without_a_string_id_is_still_reported(self):
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": True, "workstreamId": 7,
                        "matchedAsDependentRepo": True})))
        self.assertEqual((None, True), controller.register("feature"))

    def test_a_non_boolean_dependent_match_is_not_a_match(self):
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": True, "workstreamId": "ws-7",
                        "matchedAsDependentRepo": "false"})))
        self.assertEqual(("ws-7", False), controller.register("feature"))

    def test_a_controller_reason_echoing_the_credential_is_redacted(self):
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": False,
                        "error": "bad token sekret for client cid"})))
        self.assertEqual((None, False), controller.register("feature"))
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertNotIn("sekret", warning)
        self.assertNotIn(" cid", warning)
        self.assertIn("bad token *** for client ***", warning)

    def test_a_non_boolean_ok_echoing_the_credential_is_redacted(self):
        controller = self._controller(_ControllerStub(
            post=(200, {"ok": "sekret", "workstreamId": "ws-1"})))
        self.assertEqual((None, False), controller.register("feature"))
        warning = next(m for m in self.messages if m.startswith("::warning::"))
        self.assertNotIn("sekret", warning)
        self.assertIn("ok='***' in its answer", warning)

    def test_a_reason_is_left_intact_without_configured_credentials(self):
        stub = _ControllerStub(post=(200, {"ok": False, "error": "sekret"}))
        self.addCleanup(stub.close)
        messages = []
        controller = dispatch_mod.Controller(
            "git@github.com:almostrealism/common.git", "master",
            env={"CONTROLLER_URL": stub.url,
                 "GITHUB_API_RETRY_ATTEMPTS": "1", "GITHUB_API_RETRY_DELAY": "0"},
            log=messages.append)
        self.assertEqual((None, False), controller.register("feature"))
        self.assertIn("(sekret)", messages[0])

    def test_a_non_object_json_answer_is_a_warning(self):
        # Valid-but-non-object JSON must fail closed as a malformed answer rather
        # than raising AttributeError when register() calls .get on it.
        controller = self._controller(_ControllerStub(post=(200, b"\"nope\"")))
        self.assertEqual((None, False), controller.register("feature"))
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)


class ControllerRegisteredTests(unittest.TestCase):
    """The real ``Controller.registered`` against a controller stub: a lookup
    that never creates a workstream, filtered to this repository, which fails
    to None with a warning when the controller cannot answer."""

    def _controller(self, stub, env=None):
        self.addCleanup(stub.close)
        self.messages = []
        base = {"CONTROLLER_URL": stub.url, "CF_ACCESS_CLIENT_ID": "cid",
                "CF_ACCESS_CLIENT_SECRET": "sekret",
                "GITHUB_API_RETRY_ATTEMPTS": "1", "GITHUB_API_RETRY_DELAY": "0"}
        base.update(env or {})
        return dispatch_mod.Controller(
            "git@github.com:almostrealism/common.git", "master", env=base,
            log=lambda message: self.messages.append(message))

    def test_a_listed_branch_is_registered(self):
        stub = _ControllerStub(get=(200, [
            {"workstreamId": "ws-1", "defaultBranch": "other"},
            {"workstreamId": "ws-2", "defaultBranch": "feature"}]))
        controller = self._controller(stub)
        self.assertTrue(controller.registered("feature"))
        method, path, _ = stub.seen[0]
        self.assertEqual("GET", method)
        self.assertEqual(
            "/api/workstreams?repoUrl=git%40github.com%3Aalmostrealism%2Fcommon.git",
            path)
        # A lookup never posts, so it never creates a workstream.
        self.assertFalse(any(seen[0] == "POST" for seen in stub.seen))

    def test_an_unlisted_branch_is_not_registered(self):
        controller = self._controller(_ControllerStub(
            get=(200, [{"workstreamId": "ws-1", "defaultBranch": "other"}])))
        self.assertFalse(controller.registered("feature"))

    def test_a_failed_lookup_is_a_warning(self):
        controller = self._controller(_ControllerStub(get=(500, {"ok": False})))
        self.assertIsNone(controller.registered("feature"))
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_a_non_list_answer_is_a_warning(self):
        controller = self._controller(_ControllerStub(get=(200, {"ok": True})))
        self.assertIsNone(controller.registered("feature"))
        self.assertTrue(any(m.startswith("::warning::") for m in self.messages),
                        self.messages)

    def test_registered_only_is_read_from_the_environment(self):
        stub = _ControllerStub()
        self.assertFalse(self._controller(stub).registered_only)
        self.assertTrue(self._controller(
            _ControllerStub(),
            env={"REGISTERED_WORKSTREAMS_ONLY": "true"}).registered_only)


class ControllerErrorDetailTests(unittest.TestCase):
    def test_an_http_error_detail_names_the_status(self):
        import urllib.error
        error = urllib.error.HTTPError("u", 403, "Forbidden", {}, None)
        self.assertEqual("HTTP 403",
                         dispatch_mod.controller_error_detail(error))

    def test_a_connection_error_detail_names_the_reason(self):
        import urllib.error
        error = urllib.error.URLError("connection refused")
        self.assertIn("connection refused",
                      dispatch_mod.controller_error_detail(error))


if __name__ == "__main__":
    unittest.main()
