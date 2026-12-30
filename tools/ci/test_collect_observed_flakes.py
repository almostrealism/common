"""Tests for collect-observed-flakes.py.

Loaded the same way ``test_classify_failures.py`` loads its subject: the script's
name has a hyphen, so it is imported by file location rather than by ``import``.

The flake detector is driven two ways: directly, with per-attempt records built
in the test, and end-to-end through ``collect`` with a fake GitHub client backed
by recorded-shaped API payloads (a runs list, per-attempt job lists, and job
logs). The required scenarios — a fail-then-pass test is a flake, a fail-every-
attempt test is not, two lanes are counted separately, and an empty window yields
an empty list — are covered both ways.
"""
import importlib.util
import os
import unittest
import unittest.mock
import urllib.error
import urllib.request

_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_SCRIPT = os.path.join(_CI_DIR, "collect-observed-flakes.py")

_spec = importlib.util.spec_from_file_location("collect_observed_flakes", _SCRIPT)
collect_observed_flakes = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(collect_observed_flakes)


# A Surefire failure line as it appears in a test-lane job log, with the CI
# timestamp prefix the Actions log carries.
def _surefire_line(fqmethod):
    return ("2026-11-09T19:41:03.1234567Z [ERROR] %s  Time elapsed: 0.42 s  "
            "<<< FAILURE!" % fqmethod)


def _attempt(run_id, lane, attempt, failed, commit="cafe1234beef",
             created_at="2026-11-09T19:00:00Z", job_id=None):
    """One per-(run, lane, attempt) record for detect_flakes."""
    return {
        "run_id": run_id,
        "commit": commit,
        "branch": "master",
        "lane": lane,
        "attempt": attempt,
        "created_at": created_at,
        "failed": set(failed),
        "job_id": job_id if job_id is not None else run_id * 100 + attempt,
        "html_url": "https://github.com/o/r/actions/runs/%s/job/%s"
                    % (run_id, run_id * 100 + attempt),
    }


class SurefireParsingTests(unittest.TestCase):
    def test_failure_and_error_lines_name_the_class_and_method(self):
        log = "\n".join([
            _surefire_line("org.example.FooTest.computesSum"),
            "2026-11-09T19:41:04Z [ERROR] org.example.BarTest.reads  "
            "Time elapsed: 1.0 s  <<< ERROR!",
            "2026-11-09T19:41:05Z [INFO] BUILD FAILURE",
        ])
        self.assertEqual(
            collect_observed_flakes.surefire_failures(log),
            {"org.example.FooTest#computesSum", "org.example.BarTest#reads"})

    def test_the_dash_separated_line_of_the_current_plugin_is_read(self):
        # The lines a real test-lane job log carries: the per-class summary,
        # then the failing method, name and timing separated by " -- ".
        log = "\n".join([
            "2026-11-18T02:32:54.3387150Z [ERROR] Tests run: 2, Failures: 1, Errors: 0, "
            "Skipped: 0, Time elapsed: 0.018 s <<< FAILURE! -- in org.example.FooTest",
            "2026-11-18T02:32:54.3387960Z [ERROR] org.example.FooTest.computesSum "
            "-- Time elapsed: 0.003 s <<< FAILURE!",
            "2026-11-18T02:32:55.0000000Z [ERROR] org.example.BarTest.reads[2] "
            "-- Time elapsed: 1.5 s <<< ERROR!",
        ])
        self.assertEqual(
            collect_observed_flakes.surefire_failures(log),
            {"org.example.FooTest#computesSum", "org.example.BarTest#reads"})

    def test_the_class_summary_line_alone_names_no_test(self):
        log = ("2026-11-18T02:32:54.3387150Z [ERROR] Tests run: 2, Failures: 1, Errors: 0, "
               "Skipped: 0, Time elapsed: 0.018 s <<< FAILURE! -- in org.example.FooTest")
        self.assertEqual(collect_observed_flakes.surefire_failures(log), set())

    def test_parameterised_method_collapses_to_one_name(self):
        log = "\n".join([
            _surefire_line("org.example.FooTest.render[0]"),
            _surefire_line("org.example.FooTest.render[1]"),
        ])
        self.assertEqual(collect_observed_flakes.surefire_failures(log),
                         {"org.example.FooTest#render"})

    def test_a_log_with_no_failure_line_is_empty(self):
        self.assertEqual(
            collect_observed_flakes.surefire_failures("nothing to see here"), set())
        self.assertEqual(collect_observed_flakes.surefire_failures(""), set())


class LaneTests(unittest.TestCase):
    def test_a_sharded_job_reduces_to_its_lane(self):
        self.assertEqual(collect_observed_flakes.lane_of("test-media-cl (2)"),
                         "test-media-cl")
        self.assertEqual(collect_observed_flakes.lane_of("test"), "test")

    def test_only_test_lanes_are_recognised(self):
        self.assertTrue(collect_observed_flakes.is_test_lane("test-cuda (0)"))
        self.assertTrue(collect_observed_flakes.is_test_lane("test-mac"))
        self.assertFalse(collect_observed_flakes.is_test_lane("code-policy-check"))
        self.assertFalse(collect_observed_flakes.is_test_lane("build"))


class DetectFlakesTests(unittest.TestCase):
    def test_fail_then_pass_on_the_same_commit_is_a_flake(self):
        results = [
            _attempt(1, "test-mac", 1, {"org.example.FooTest#a"}),
            _attempt(1, "test-mac", 2, set()),  # re-run passed
        ]
        flakes = collect_observed_flakes.detect_flakes(results)
        self.assertEqual(len(flakes), 1)
        self.assertEqual(flakes[0]["test"], "org.example.FooTest#a")
        self.assertEqual(flakes[0]["lane"], "test-mac")
        self.assertEqual(flakes[0]["count"], 1)
        # The failing attempt's job is recorded as evidence to open.
        self.assertEqual([e["attempt"] for e in flakes[0]["evidence"]], [1])

    def test_fail_in_every_attempt_is_not_a_flake(self):
        results = [
            _attempt(2, "test-mac", 1, {"org.example.BarTest#b"}),
            _attempt(2, "test-mac", 2, {"org.example.BarTest#b"}),
            _attempt(2, "test-mac", 3, {"org.example.BarTest#b"}),
        ]
        self.assertEqual(collect_observed_flakes.detect_flakes(results), [])

    def test_two_lanes_are_counted_separately(self):
        results = [
            _attempt(3, "test-mac", 1, {"org.example.FooTest#a"}),
            _attempt(3, "test-mac", 2, set()),
            _attempt(3, "test-cuda", 1, {"org.example.FooTest#a"}),
            _attempt(3, "test-cuda", 2, set()),
        ]
        flakes = collect_observed_flakes.detect_flakes(results)
        self.assertEqual(len(flakes), 2)
        self.assertEqual({f["lane"] for f in flakes}, {"test-mac", "test-cuda"})
        for flake in flakes:
            self.assertEqual(flake["test"], "org.example.FooTest#a")
            self.assertEqual(flake["count"], 1)

    def test_an_empty_input_is_an_empty_list(self):
        self.assertEqual(collect_observed_flakes.detect_flakes([]), [])

    def test_ranked_by_frequency_then_recency(self):
        results = [
            # one lane, one flake, two commits -> count 2
            _attempt(10, "test-mac", 1, {"org.example.FooTest#a"},
                     commit="c1", created_at="2026-11-01T00:00:00Z"),
            _attempt(10, "test-mac", 2, set(), commit="c1",
                     created_at="2026-11-01T00:00:00Z"),
            _attempt(11, "test-mac", 1, {"org.example.FooTest#a"},
                     commit="c2", created_at="2026-11-02T00:00:00Z"),
            _attempt(11, "test-mac", 2, set(), commit="c2",
                     created_at="2026-11-02T00:00:00Z"),
            # a second flake, count 1
            _attempt(12, "test-cuda", 1, {"org.example.BarTest#b"},
                     commit="c3", created_at="2026-11-03T00:00:00Z"),
            _attempt(12, "test-cuda", 2, set(), commit="c3",
                     created_at="2026-11-03T00:00:00Z"),
        ]
        flakes = collect_observed_flakes.detect_flakes(results)
        self.assertEqual([f["test"] for f in flakes],
                         ["org.example.FooTest#a", "org.example.BarTest#b"])
        self.assertEqual(flakes[0]["count"], 2)
        self.assertEqual(flakes[0]["commits"], ["c1", "c2"])


class RenderTests(unittest.TestCase):
    def test_empty_renders_the_fallback_note(self):
        text = collect_observed_flakes.render([])
        self.assertIn("No confirmed flakes", text)
        self.assertIn("fall back", text.lower())

    def test_a_flake_renders_its_lane_count_and_evidence_link(self):
        results = [
            _attempt(5, "test-cuda", 1, {"org.example.FooTest#a"}, job_id=999),
            _attempt(5, "test-cuda", 2, set()),
        ]
        text = collect_observed_flakes.render(
            collect_observed_flakes.detect_flakes(results))
        self.assertIn("org.example.FooTest#a", text)
        self.assertIn("test-cuda", text)
        self.assertIn("CUDA", text)  # the friendly lane label
        self.assertIn("999", text)  # the attempt job id, for the agent to open


class _FakeClient:
    """A GitHub client backed by recorded-shaped payloads.

    ``runs`` is the workflow-runs list; ``attempt_jobs`` maps (run_id, attempt)
    to that attempt's jobs list; ``logs`` maps a job id to its log text."""

    def __init__(self, runs, attempt_jobs, logs):
        self._runs = runs
        self._attempt_jobs = attempt_jobs
        self._logs = logs

    def list_workflow_runs(self, max_runs):
        return self._runs[:max_runs]

    def list_attempt_jobs(self, run_id, attempt):
        return self._attempt_jobs.get((run_id, attempt), [])

    def job_log(self, job_id):
        return self._logs.get(job_id, "")


def _run(run_id, attempt, sha="cafe12340000beef", name="Build and Test",
         started="2026-11-09T19:00:00Z", branch="master"):
    return {
        "id": run_id,
        "name": name,
        "run_attempt": attempt,
        "head_sha": sha,
        "head_branch": branch,
        "run_started_at": started,
        "created_at": started,
    }


def _job(job_id, name, conclusion):
    return {
        "id": job_id,
        "name": name,
        "conclusion": conclusion,
        "html_url": "https://github.com/o/r/actions/runs/1/job/%s" % job_id,
    }


class CollectEndToEndTests(unittest.TestCase):
    """``collect`` over recorded-shaped GitHub API payloads."""

    def test_fail_then_pass_is_a_flake_two_lanes_separate(self):
        runs = [_run(100, attempt=2)]
        attempt_jobs = {
            (100, 1): [_job(1001, "test-mac", "failure"),
                       _job(1002, "test-cuda", "failure"),
                       _job(1003, "build", "success")],
            (100, 2): [_job(2001, "test-mac", "success"),
                       _job(2002, "test-cuda", "success")],
        }
        logs = {
            1001: _surefire_line("org.example.FooTest.render"),
            1002: _surefire_line("org.example.FooTest.render"),
        }
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(len(flakes), 2)
        self.assertEqual({f["lane"] for f in flakes}, {"test-mac", "test-cuda"})
        for flake in flakes:
            self.assertEqual(flake["test"], "org.example.FooTest#render")

    def test_a_persistent_failure_is_not_collected(self):
        runs = [_run(200, attempt=3)]
        fail = _surefire_line("org.example.BarTest.b")
        attempt_jobs = {
            (200, n): [_job(2000 + n, "test", "failure")] for n in (1, 2, 3)
        }
        logs = {2000 + n: fail for n in (1, 2, 3)}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(flakes, [])

    def test_a_run_that_was_never_retried_contributes_nothing(self):
        runs = [_run(300, attempt=1)]
        attempt_jobs = {(300, 1): [_job(3001, "test", "failure")]}
        logs = {3001: _surefire_line("org.example.BazTest.c")}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(flakes, [])

    def test_a_differently_named_workflow_is_ignored(self):
        runs = [_run(400, attempt=2, name="Deploy Controller Stack")]
        attempt_jobs = {
            (400, 1): [_job(4001, "test", "failure")],
            (400, 2): [_job(4002, "test", "success")],
        }
        logs = {4001: _surefire_line("org.example.FooTest.a")}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(flakes, [])

    def test_a_caller_named_workflow_is_read_when_named(self):
        """A repository whose CI workflow has another display name names it, and
        its retried runs are then read exactly as "Build and Test" runs are."""
        runs = [_run(410, attempt=2, name="Analysis")]
        attempt_jobs = {
            (410, 1): [_job(4101, "test-mac", "failure")],
            (410, 2): [_job(4102, "test-mac", "success")],
        }
        logs = {4101: _surefire_line("org.example.FooTest.a")}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), workflow_name="Analysis",
            window_days=None)
        self.assertEqual([f["test"] for f in flakes], ["org.example.FooTest#a"])

    def test_main_reads_the_workflow_name_from_the_environment(self):
        """qa-round.yaml passes its ci-workflow-name input as CI_WORKFLOW_NAME;
        unset or empty keeps "Build and Test"."""
        for env_value, expected in (("Analysis", "Analysis"),
                                    ("", "Build and Test"),
                                    (None, "Build and Test")):
            with self.subTest(env_value=env_value):
                env = {"GITHUB_TOKEN": "t"}
                if env_value is not None:
                    env["CI_WORKFLOW_NAME"] = env_value
                with unittest.mock.patch.dict(os.environ, env, clear=False), \
                        unittest.mock.patch.object(collect_observed_flakes, "GitHubClient"), \
                        unittest.mock.patch.object(collect_observed_flakes, "collect",
                                                   return_value=[]) as collect:
                    if env_value is None:
                        os.environ.pop("CI_WORKFLOW_NAME", None)
                    with unittest.mock.patch("sys.stdout"):
                        self.assertEqual(0, collect_observed_flakes.main(["--repo", "o/r"]))
                self.assertEqual(expected, collect.call_args.kwargs["workflow_name"])

    def test_an_empty_window_produces_an_empty_list_without_error(self):
        flakes = collect_observed_flakes.collect(
            _FakeClient([], {}, {}), window_days=14)
        self.assertEqual(flakes, [])
        self.assertIn("No confirmed flakes", collect_observed_flakes.render(flakes))

    def test_runs_outside_the_window_are_dropped(self):
        import datetime
        now = datetime.datetime(2026, 11, 10, tzinfo=datetime.timezone.utc)
        runs = [_run(500, attempt=2, started="2026-01-01T00:00:00Z")]
        attempt_jobs = {
            (500, 1): [_job(5001, "test", "failure")],
            (500, 2): [_job(5002, "test", "success")],
        }
        logs = {5001: _surefire_line("org.example.FooTest.a")}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=14, now=now)
        self.assertEqual(flakes, [])

    def test_a_failed_lane_with_no_surefire_output_is_not_a_false_flake(self):
        # Attempt 1 fails a real test; attempt 2's lane fails before any test
        # ran (a setup/build failure, no Surefire line). The attempt-2 failure
        # is not evidence the test passed, so no flake is reported — recording
        # it as an empty (all-passed) set would be a false confirmed flake.
        runs = [_run(600, attempt=2)]
        attempt_jobs = {
            (600, 1): [_job(6001, "test", "failure")],
            (600, 2): [_job(6002, "test", "failure")],
        }
        logs = {
            6001: _surefire_line("org.example.FooTest.a"),
            6002: "2026-11-09T19:41:03Z setup-java failed: could not download JDK",
        }
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(flakes, [])

    def test_a_persistent_failure_in_one_shard_is_not_a_false_flake(self):
        # A sharded lane: shard 3 fails the same test in every attempt while its
        # sibling shard 4 (a different test subset) passes. Collapsing shards to
        # the lane before comparing attempts would pair shard 3's failure with
        # shard 4's pass and report a false flake; comparing per shard does not.
        runs = [_run(700, attempt=2)]
        fail = _surefire_line("org.example.BarTest.b")
        attempt_jobs = {
            (700, 1): [_job(7001, "test-media-cl (3)", "failure"),
                       _job(7002, "test-media-cl (4)", "success")],
            (700, 2): [_job(7003, "test-media-cl (3)", "failure"),
                       _job(7004, "test-media-cl (4)", "success")],
        }
        logs = {7001: fail, 7003: fail}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(flakes, [])

    def test_a_flake_within_a_shard_is_detected_and_reported_by_lane(self):
        # The same shard fails then passes on re-run: a genuine flake. It is
        # still detected, and the output collapses the shard suffix to the lane.
        runs = [_run(800, attempt=2)]
        attempt_jobs = {
            (800, 1): [_job(8001, "test-media-cl (3)", "failure"),
                       _job(8002, "test-media-cl (4)", "success")],
            (800, 2): [_job(8003, "test-media-cl (3)", "success"),
                       _job(8004, "test-media-cl (4)", "success")],
        }
        logs = {8001: _surefire_line("org.example.BarTest.b")}
        flakes = collect_observed_flakes.collect(
            _FakeClient(runs, attempt_jobs, logs), window_days=None)
        self.assertEqual(len(flakes), 1)
        self.assertEqual(flakes[0]["test"], "org.example.BarTest#b")
        self.assertEqual(flakes[0]["lane"], "test-media-cl")  # shard collapsed


class WorkflowScopedListingTests(unittest.TestCase):
    """The run listing is scoped to the Build and Test workflow, not the whole
    repository, so the run cap bounds Build-and-Test runs directly."""

    def test_run_listing_requests_the_workflow_scoped_endpoint(self):
        captured = []

        class _CapturingClient(collect_observed_flakes.GitHubClient):
            def _request(self, path, raw=False):
                captured.append(path)
                return {"workflow_runs": []}

        client = _CapturingClient("owner/name", token="")
        client.list_workflow_runs(50)
        self.assertEqual(len(captured), 1)
        self.assertIn(
            "/actions/workflows/%s/runs" % collect_observed_flakes.WORKFLOW_FILE,
            captured[0])
        self.assertNotIn("/actions/runs?", captured[0])


class _OffsetPagingClient(collect_observed_flakes.GitHubClient):
    """Pages ids 1..total the way GitHub does: page ``p`` of size ``n`` starts
    at offset ``(p - 1) * n``, so a page size that changes between requests
    moves the offset."""

    def __init__(self, total):
        super().__init__("owner/name", token="")
        self.total = total
        self.paths = []

    def _request(self, path, raw=False):
        self.paths.append(path)
        query = dict(part.split("=", 1) for part in path.split("?", 1)[1].split("&"))
        per_page, page = int(query["per_page"]), int(query["page"])
        start = (page - 1) * per_page
        items = [{"id": i} for i in range(start + 1, min(start + per_page, self.total) + 1)]
        if "/pulls?" in path:
            return items
        return {"workflow_runs": items, "jobs": items}


class FixedPageSizeTests(unittest.TestCase):
    """Every pager keeps ``per_page`` fixed, so no page is fetched twice and no
    page is skipped when the cap is not a multiple of the page size."""

    def test_run_listing_fetches_each_run_once(self):
        client = _OffsetPagingClient(300)
        runs = client.list_workflow_runs(150)
        ids = [r["id"] for r in runs]
        self.assertEqual(150, len(ids))
        self.assertEqual(150, len(set(ids)))
        self.assertEqual(150, max(ids))

    def test_every_pager_requests_a_single_page_size(self):
        client = _OffsetPagingClient(250)
        client.list_workflow_runs(250)
        client.list_attempt_jobs(1, 1)
        client.list_open_pulls("master")
        sizes = {p.split("per_page=", 1)[1].split("&", 1)[0] for p in client.paths}
        self.assertEqual({"100"}, sizes)
        self.assertEqual(list(range(1, 251)),
                         [j["id"] for j in client.list_attempt_jobs(1, 1)])


class RequestTimeoutTests(unittest.TestCase):
    """Every GitHub API read is bounded by a timeout, so a stalled connection
    cannot hang the leads step instead of reaching its best-effort fallback."""

    def test_request_passes_a_bounded_timeout_to_urlopen(self):
        import contextlib
        import urllib.request

        captured = {}

        class _FakeResponse:
            def read(self):
                return b"{}"

        @contextlib.contextmanager
        def _fake_urlopen(request, timeout=None):
            captured["timeout"] = timeout
            yield _FakeResponse()

        original = urllib.request.urlopen
        urllib.request.urlopen = _fake_urlopen
        try:
            client = collect_observed_flakes.GitHubClient("owner/name", token="")
            client._request("/repos/owner/name/actions/runs")
        finally:
            urllib.request.urlopen = original

        self.assertEqual(captured["timeout"],
                         collect_observed_flakes.REQUEST_TIMEOUT_SECONDS)
        self.assertIsNotNone(collect_observed_flakes.REQUEST_TIMEOUT_SECONDS)
        self.assertGreater(collect_observed_flakes.REQUEST_TIMEOUT_SECONDS, 0)


class RedirectAuthorizationTests(unittest.TestCase):
    """The token goes to the API, never to where the API redirects.

    GitHub answers a job-log request with a redirect to a pre-signed storage
    URL. The storage service rejects a request that also carries an
    ``Authorization`` header (HTTP 401), so a token forwarded across the
    redirect makes every log read fail. That is what stopped "Master Failure
    Dispatch" from reading the failing lanes of a red master run."""

    def setUp(self):
        import http.server
        import threading

        seen = self.seen = []

        class _Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.path, self.headers.get("Authorization")))
                if self.path.endswith("/logs"):
                    self.send_response(302)
                    self.send_header("Location", "/storage/log.txt?signature=x")
                    self.end_headers()
                    return
                if self.headers.get("Authorization"):
                    self.send_response(401)
                    self.end_headers()
                    return
                body = b"the job log"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        self.server = http.server.HTTPServer(("127.0.0.1", 0), _Handler)
        thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def test_a_redirected_log_read_does_not_forward_the_token(self):
        client = collect_observed_flakes.GitHubClient(
            "owner/name", token="secret",
            api="http://127.0.0.1:%d" % self.server.server_address[1])
        self.assertEqual("the job log", client.job_log(42))
        self.assertEqual("Bearer secret", self.seen[0][1])
        self.assertIsNone(self.seen[1][1])


class _FakeResponse:
    """A context-manager stand-in for the object urlopen returns."""

    def __init__(self, body):
        self._body = body

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def read(self):
        return self._body


class ReadWithRetryTests(unittest.TestCase):
    """The shared transient-retry wrapper every GitHubClient read and the
    labeller's writes go through: a 5xx/429/connection failure is retried,
    bounded by the attempt cap, while any other 4xx is raised at once."""

    def _urlopen(self, outcomes):
        """A fake urlopen that yields each outcome of ``outcomes`` in turn —
        an Exception is raised, anything else is returned as the response body —
        and records how many times it was called in ``self.calls``."""
        self.calls = 0
        iterator = iter(outcomes)

        def fake(request, timeout=None):
            self.calls += 1
            outcome = next(iterator)
            if isinstance(outcome, Exception):
                raise outcome
            return _FakeResponse(outcome)

        return fake

    def _http_error(self, code):
        return urllib.error.HTTPError(
            "https://api.github.com/x", code, "err", {}, None)

    def _run(self, outcomes, attempts=5):
        with unittest.mock.patch.object(
                collect_observed_flakes.urllib.request, "urlopen",
                self._urlopen(outcomes)):
            return collect_observed_flakes.read_with_retry(
                urllib.request.Request("https://api.github.com/x"),
                attempts=attempts, delay=0)

    def test_a_5xx_is_retried_then_succeeds(self):
        body = self._run([self._http_error(502), self._http_error(503), b"ok"])
        self.assertEqual(b"ok", body)
        self.assertEqual(3, self.calls)

    def test_a_429_is_retried_then_succeeds(self):
        body = self._run([self._http_error(429), b"ok"])
        self.assertEqual(b"ok", body)
        self.assertEqual(2, self.calls)

    def test_a_connection_error_is_retried_then_succeeds(self):
        body = self._run([urllib.error.URLError("connection refused"), b"ok"])
        self.assertEqual(b"ok", body)
        self.assertEqual(2, self.calls)

    def test_a_timeout_is_retried_then_succeeds(self):
        body = self._run([TimeoutError("timed out"), b"ok"])
        self.assertEqual(b"ok", body)
        self.assertEqual(2, self.calls)

    def test_a_connection_reset_is_retried_then_succeeds(self):
        # A reset raised at the urlopen boundary. ConnectionResetError is a
        # sibling of URLError (both extend OSError), not a subclass, so it is
        # retried only because ConnectionError is in the retryable set.
        body = self._run([ConnectionResetError("connection reset by peer"), b"ok"])
        self.assertEqual(b"ok", body)
        self.assertEqual(2, self.calls)

    def test_a_reset_surfaced_by_read_is_retried_then_succeeds(self):
        # The real streaming case: urlopen returns, but response.read() raises
        # ConnectionResetError directly while the body is read (it is not wrapped
        # in a URLError). The retry wraps the whole urlopen-and-read, so the next
        # attempt gets a clean response.
        class _ResettingResponse:
            def __init__(self, raises):
                self._raises = raises

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                if self._raises:
                    raise ConnectionResetError("connection reset by peer")
                return b"ok"

        calls = {"n": 0}

        def fake(request, timeout=None):
            calls["n"] += 1
            return _ResettingResponse(raises=calls["n"] == 1)

        with unittest.mock.patch.object(
                collect_observed_flakes.urllib.request, "urlopen", fake):
            body = collect_observed_flakes.read_with_retry(
                urllib.request.Request("https://api.github.com/x"),
                attempts=5, delay=0)
        self.assertEqual(b"ok", body)
        self.assertEqual(2, calls["n"])

    def test_a_404_is_raised_immediately_without_retry(self):
        with self.assertRaises(urllib.error.HTTPError) as caught:
            self._run([self._http_error(404), b"unreached"])
        self.assertEqual(404, caught.exception.code)
        self.assertEqual(1, self.calls)

    def test_a_403_is_raised_immediately_without_retry(self):
        with self.assertRaises(urllib.error.HTTPError):
            self._run([self._http_error(403), b"unreached"])
        self.assertEqual(1, self.calls)

    def test_a_persistent_5xx_is_bounded_by_the_attempt_cap(self):
        with self.assertRaises(urllib.error.HTTPError):
            self._run([self._http_error(503)] * 10, attempts=4)
        self.assertEqual(4, self.calls)


if __name__ == "__main__":
    unittest.main()
