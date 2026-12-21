"""Guard: the recurring-QA cadence gate must actually bound the cadence.

The documentation review was supposed to run at most once a day. It did not.
The branch names it left behind record five separate days with two rounds on
each, and 26 abandoned workstreams had accumulated behind them by the time
anybody counted. The cap lived in a GitHub Actions cache marker, and every
cache miss silently authorised an extra run — a miss looks exactly like "no
run yet today", and nothing reports it.

``tools/ci/qa-cadence.sh`` replaces that with a decision derived from the
branches the job already creates. This exercises it against a real git remote,
because the parts most likely to be wrong are the date arithmetic and the
lexical "newest branch" assumption, and neither can be checked by reading.

Most tests leave the token unset, which is the documented path that skips
the GitHub API. The awaiting-PR condition cannot be exercised that way, so its
tests point ``GITHUB_API_URL`` at a local stub of the pulls endpoint.
"""

import json
import os
import subprocess
import threading
import unittest
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "qa-cadence.sh")


# One clock for the whole module. Reading the wall clock per call would let
# two stamps in a single test straddle a UTC midnight, and the failure would
# surface once at 00:00 and never reproduce.
_NOW = datetime.now(timezone.utc)


def _stamp(days_ago):
    """Returns a branch-name date that many days before the fixed clock."""
    return (_NOW - timedelta(days=days_ago)).strftime("%Y%m%d")


def _full_stamp(hours_ago):
    """Returns a branch-name "YYYYMMDD-HHMMSS" that many hours before the fixed clock."""
    return (_NOW - timedelta(hours=hours_ago)).strftime("%Y%m%d-%H%M%S")


class _PullsStub:
    """A local stand-in for the GitHub pulls endpoint.

    ``open_heads`` are the head refs listed as open PRs; ``heads_with_prs``
    are the head refs that have a PR in any state. Every query is recorded
    so a test can tell which lookups the gate made.
    """

    def __init__(self, open_heads=(), heads_with_prs=()):
        self.open_heads = list(open_heads)
        self.heads_with_prs = set(heads_with_prs) | set(open_heads)
        self.queries = []
        stub = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                query = parse_qs(urlparse(self.path).query)
                stub.queries.append(query)
                if query.get("state") == ["open"]:
                    body = [{"number": n, "head": {"ref": ref}}
                            for n, ref in enumerate(stub.open_heads, start=1)]
                else:
                    ref = query["head"][0].split(":", 1)[1]
                    body = [{"number": 1}] if ref in stub.heads_with_prs else []
                data = json.dumps(body).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = "http://127.0.0.1:%d" % self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class _GateTestBase(unittest.TestCase):
    """A throwaway remote and a runner for the gate against it."""

    def setUp(self):
        import tempfile
        self.tmp = tempfile.mkdtemp(prefix="qa-cadence-test-")
        self.origin = os.path.join(self.tmp, "origin.git")
        self.work = os.path.join(self.tmp, "work")
        self._git("init", "-q", "--bare", self.origin, cwd=self.tmp)
        self._git("init", "-q", self.work, cwd=self.tmp)
        self._git("config", "user.email", "t@t.t")
        self._git("config", "user.name", "t")
        self._git("commit", "-q", "--allow-empty", "-m", "init")
        self._git("remote", "add", "origin", self.origin)

    def tearDown(self):
        import shutil
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _git(self, *args, cwd=None):
        subprocess.run(["git"] + list(args), cwd=cwd or self.work,
                       check=True, capture_output=True)

    def _branch(self, name):
        """Publishes a branch on the fake remote."""
        self._git("branch", "-q", name)
        self._git("push", "-q", "origin", name)

    def _decide(self, prefix="qa/docs-", interval="7", force="false",
                grace="0", api=None, ignore_interval="false", extra=None):
        """Runs the gate and returns its ``(run, reason)`` outputs.

        With ``api`` (a :class:`_PullsStub`) the GitHub queries go to the
        stub; without it the token is unset and they are skipped. ``extra``
        is added to the environment last. Every output, ``rounds`` and
        ``live`` among them, is kept in ``self.outputs``.
        """
        env = dict(os.environ)
        env.update({
            "BRANCH_PREFIX": prefix,
            "MIN_INTERVAL_DAYS": interval,
            "PR_GRACE_HOURS": grace,
            "REMOTE": "origin",
            "FORCE": force,
            "IGNORE_INTERVAL": ignore_interval,
            # The branch stamps come from _NOW; the gate must age them
            # against the same clock, or a run straddling midnight fails.
            "CADENCE_NOW_EPOCH": str(int(_NOW.timestamp())),
            # Unset so the open-PR half is skipped; see the module docstring.
            "GITHUB_REPOSITORY": "",
            "GITHUB_TOKEN": "",
        })
        if api is not None:
            env.update({
                "GITHUB_REPOSITORY": "owner/repo",
                "GITHUB_TOKEN": "token",
                "GITHUB_API_URL": api.url,
            })
        env.update(extra or {})
        env.pop("GITHUB_OUTPUT", None)
        result = subprocess.run(["bash", _SCRIPT], cwd=self.work, env=env,
                                capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        out = dict(
            line.split("=", 1) for line in result.stdout.splitlines()
            if line.startswith(("run=", "reason=", "rounds=", "live="))
        )
        self.outputs = out
        return out.get("run"), out.get("reason")


class QaCadenceTests(_GateTestBase):
    """End-to-end runs of the gate against a throwaway remote."""

    def test_first_run_is_allowed(self):
        self.assertEqual(("true", "first-run"), self._decide())

    def test_run_older_than_the_interval_is_due(self):
        self._branch("qa/docs-%s-010101" % _stamp(30))
        self.assertEqual(("true", "due"), self._decide())

    def test_run_inside_the_interval_is_blocked(self):
        self._branch("qa/docs-%s-010101" % _stamp(2))
        self.assertEqual(("false", "too-recent"), self._decide())

    def test_same_day_second_run_is_blocked(self):
        # The exact failure that produced two rounds on five separate days.
        self._branch("qa/docs-%s-001229" % _stamp(0))
        self.assertEqual(("false", "too-recent"), self._decide())

    def test_newest_branch_decides_not_the_oldest(self):
        # Both present: the recent one must win. Reading the oldest would
        # make the gate permanently open once any old branch exists.
        self._branch("qa/docs-%s-010101" % _stamp(30))
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("false", "too-recent"), self._decide())

    def test_boundary_day_is_due(self):
        self._branch("qa/docs-%s-010101" % _stamp(7))
        self.assertEqual(("true", "due"), self._decide())

    def test_fractional_interval_blocks_a_run_inside_it(self):
        # Regression: `[ 1 -lt 1.1 ]` errors, so the integer test took its
        # else branch and a fractional interval made every round due.
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("false", "too-recent"), self._decide(interval="1.1"))

    def test_fractional_interval_is_due_on_the_next_whole_day(self):
        self._branch("qa/docs-%s-010101" % _stamp(2))
        self.assertEqual(("true", "due"), self._decide(interval="1.1"))

    def test_fractional_interval_below_one_day_blocks_the_same_day(self):
        self._branch("qa/docs-%s-010101" % _stamp(0))
        self.assertEqual(("false", "too-recent"), self._decide(interval="0.5"))

    def test_the_caller_clock_decides_the_age(self):
        """The gate ages branches against CADENCE_NOW_EPOCH, not its own clock."""
        self._branch("qa/docs-%s-010101" % _stamp(0))
        later = str(int((_NOW + timedelta(days=2)).timestamp()))
        self.assertEqual(("true", "due"),
                         self._decide(interval="1.1", extra={"CADENCE_NOW_EPOCH": later}))
        self.assertEqual(("false", "too-recent"), self._decide(interval="1.1"))

    def test_an_invalid_clock_is_rejected(self):
        env = dict(os.environ, BRANCH_PREFIX="qa/docs-", REMOTE="origin",
                   CADENCE_NOW_EPOCH="yesterday", GITHUB_REPOSITORY="",
                   GITHUB_TOKEN="")
        env.pop("GITHUB_OUTPUT", None)
        result = subprocess.run(["bash", _SCRIPT], cwd=self.work, env=env,
                                capture_output=True, text=True)
        self.assertEqual(1, result.returncode)
        self.assertIn("CADENCE_NOW_EPOCH", result.stderr)

    def test_invalid_interval_is_rejected_rather_than_read_as_due(self):
        self._branch("qa/docs-%s-010101" % _stamp(30))
        for bad in ("-1", "abc", "1.", ".5", "1e3", "7 days"):
            env = dict(os.environ, BRANCH_PREFIX="qa/docs-", REMOTE="origin",
                       MIN_INTERVAL_DAYS=bad, GITHUB_REPOSITORY="",
                       GITHUB_TOKEN="")
            env.pop("GITHUB_OUTPUT", None)
            result = subprocess.run(["bash", _SCRIPT], cwd=self.work, env=env,
                                    capture_output=True, text=True)
            self.assertEqual(1, result.returncode, bad)
            self.assertIn("MIN_INTERVAL_DAYS must be", result.stderr, bad)
            self.assertNotIn("run=", result.stdout, bad)

    def test_prefixes_are_independent(self):
        # A docs round must not hold off a defect hunt, or the two jobs
        # would starve each other.
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("true", "first-run"), self._decide(prefix="qa/defect-"))

    def test_unrelated_branches_are_ignored(self):
        self._branch("feature/something")
        self._branch("master-ish")
        self.assertEqual(("true", "first-run"), self._decide())

    def test_force_overrides_a_recent_run(self):
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("true", "forced"), self._decide(force="true"))

    def test_interval_override_allows_a_recent_run(self):
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("true", "interval-ignored"),
                         self._decide(ignore_interval="true"))

    def test_interval_override_does_not_bypass_an_open_pr(self):
        # Unlike force, the override must never stack a round on an open one.
        api = _PullsStub(open_heads=["qa/docs-%s-010101" % _stamp(1)])
        self.addCleanup(api.close)
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("false", "pr-open"),
                         self._decide(ignore_interval="true", api=api))

    def test_interval_override_does_not_bypass_an_in_progress_round(self):
        # The override lifts the interval, which on the QA jobs is otherwise
        # the only spacing. A round whose agent is still working has created
        # its branch but not opened its PR yet; with a grace window the gate
        # must still hold off, or the override would start a duplicate and the
        # archive step that follows run=true would retire the live round.
        api = _PullsStub()
        self.addCleanup(api.close)
        self._branch("qa/docs-" + _full_stamp(1))
        self.assertEqual(("false", "awaiting-pr"),
                         self._decide(ignore_interval="true", grace="24", api=api))

    def test_unset_interval_override_keeps_the_interval(self):
        # A push to master passes the dispatch input through as "".
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("false", "too-recent"),
                         self._decide(ignore_interval=""))

    def test_unparseable_branch_date_does_not_block_forever(self):
        # Erring toward running is right here: a name the gate cannot read
        # would otherwise disable the job silently and permanently.
        self._branch("qa/docs-not-a-date")
        run, reason = self._decide()
        self.assertEqual("true", run)
        self.assertEqual("unparseable-branch-date", reason)

    def test_undated_branch_cannot_mask_a_recent_run(self):
        # Regression. Selecting the lexically-last branch name made a single
        # undated name shadow every real run: anything starting with a letter
        # sorts after "2026...", so it was read as "the most recent run",
        # failed to parse, and fell through to "treat as due". One such branch
        # held the gate permanently open — the exact behaviour this script
        # exists to prevent, and invisible because each run looked reasonable.
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self._branch("qa/docs-not-a-date")
        self.assertEqual(("false", "too-recent"), self._decide())

    def test_undated_branch_does_not_hide_an_old_run_either(self):
        # The same selection, in the direction that should run: the dated
        # branch is old, so the answer is "due" for that reason rather than
        # because the undated name was unreadable.
        self._branch("qa/docs-%s-010101" % _stamp(30))
        self._branch("qa/docs-zzz-placeholder")
        self.assertEqual(("true", "due"), self._decide())

    def test_dated_branch_is_chosen_regardless_of_sort_position(self):
        # Undated names on both sides of the digits, so the fix cannot be
        # passing by accident of where one of them happens to sort.
        self._branch("qa/docs-AAA-before")
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self._branch("qa/docs-zzz-after")
        self.assertEqual(("false", "too-recent"), self._decide())


class AwaitingPrTests(_GateTestBase):
    """The awaiting-PR condition, configured as the planning job uses it.

    The planning job has no interval (``MIN_INTERVAL_DAYS=0``): one round
    may be open at a time, and the next may start as soon as it closes.
    Its agent opens the round's PR only when it finishes, so without this
    condition a merge landing while the agent works starts a second round
    beside the first — how project/plan-20260926-172935 and
    project/plan-20260926-174202 came to exist twelve minutes apart.
    """

    PREFIX = "project/plan-"

    def _plan(self, api, grace="24", force="false"):
        self.addCleanup(api.close)
        return self._decide(prefix=self.PREFIX, interval="0", grace=grace,
                            force=force, api=api)

    def test_no_planning_branch_starts_a_round(self):
        self.assertEqual(("true", "first-run"), self._plan(_PullsStub()))

    def test_a_new_branch_without_a_pr_holds_off_a_second_round(self):
        # The regression: the first round had no commits and no PR yet.
        self._branch(self.PREFIX + _full_stamp(0.2))
        self.assertEqual(("false", "awaiting-pr"), self._plan(_PullsStub()))

    def test_a_titled_branch_is_aged_by_its_stamp(self):
        self._branch(self.PREFIX + _full_stamp(1) + "-some-title")
        self.assertEqual(("false", "awaiting-pr"), self._plan(_PullsStub()))

    def test_an_open_plan_pr_holds_off_a_second_round(self):
        branch = self.PREFIX + _full_stamp(72)
        self._branch(branch)
        self.assertEqual(("false", "pr-open"),
                         self._plan(_PullsStub(open_heads=[branch])))

    def test_a_merged_or_closed_round_does_not_hold_anything_off(self):
        # A branch left behind after its PR was merged or closed is
        # history, not a round in progress, however recent it is.
        branch = self.PREFIX + _full_stamp(1)
        self._branch(branch)
        self.assertEqual(("true", "due"),
                         self._plan(_PullsStub(heads_with_prs=[branch])))

    def test_a_branch_that_never_opened_a_pr_stops_blocking_after_the_window(self):
        # An agent that failed without opening a PR must not stop
        # planning for good.
        self._branch(self.PREFIX + _full_stamp(30))
        self.assertEqual(("true", "due"), self._plan(_PullsStub()))

    def test_a_branch_without_a_time_is_not_treated_as_in_progress(self):
        self._branch(self.PREFIX + _stamp(0) + "-runner-fleet-monitoring")
        self.assertEqual(("true", "due"), self._plan(_PullsStub()))

    def test_open_prs_under_other_prefixes_do_not_count(self):
        self.assertEqual(("true", "first-run"),
                         self._plan(_PullsStub(open_heads=["qa/docs-20260926-172839"])))

    def test_the_condition_is_off_unless_a_window_is_set(self):
        # With PR_GRACE_HOURS unset the awaiting-PR condition must not fire at
        # all: the only query made is the open-PR listing, and a branch without
        # a PR does not hold the gate off. (The QA jobs do set a window now, so
        # that the interval override cannot stack on an in-progress round; this
        # pins the script's behaviour when no window is configured.)
        api = _PullsStub()
        self._branch(self.PREFIX + _full_stamp(0.2))
        self.assertEqual(("true", "due"), self._plan(api, grace="0"))
        self.assertTrue(all(q.get("state") == ["open"] for q in api.queries))

    def test_force_overrides_a_round_in_progress(self):
        self._branch(self.PREFIX + _full_stamp(0.2))
        self.assertEqual(("true", "forced"), self._plan(_PullsStub(), force="true"))


class MaxRoundsTests(_GateTestBase):
    """Several rounds at once, as the task-planning job allows them.

    Each task-planning round plans a different task on its own branch, so a
    job may allow up to ``MAX_ROUNDS`` in progress. A round counts as in
    progress exactly as it does for a one-round job: an open PR, or a branch
    within the grace window that has not opened one. The rounds found are
    reported as ``live`` so the archive step that follows a ``run=true``
    leaves them alone.
    """

    PREFIX = "project/task-"

    def _plan(self, api, rounds="4"):
        self.addCleanup(api.close)
        return self._decide(prefix=self.PREFIX, interval="0", grace="24", api=api,
                            extra={"MAX_ROUNDS": rounds})

    def _branches(self, count, hours_ago):
        names = [self.PREFIX + _full_stamp(hours_ago + i) for i in range(count)]
        for name in names:
            self._branch(name)
        return names

    def test_open_rounds_below_the_limit_leave_room(self):
        open_prs = self._branches(3, 48)
        self.assertEqual(("true", "due"), self._plan(_PullsStub(open_heads=open_prs)))
        self.assertEqual("3", self.outputs["rounds"])
        self.assertEqual(sorted(open_prs), sorted(self.outputs["live"].split()))

    def test_open_rounds_at_the_limit_hold_off_another(self):
        open_prs = self._branches(4, 48)
        self.assertEqual(("false", "pr-open"), self._plan(_PullsStub(open_heads=open_prs)))

    def test_rounds_awaiting_their_pr_count_toward_the_limit(self):
        open_prs = self._branches(2, 48)
        awaiting = self._branches(2, 1)
        self.assertEqual(("false", "awaiting-pr"),
                         self._plan(_PullsStub(open_heads=open_prs)))
        self.assertEqual("4", self.outputs["rounds"])
        self.assertEqual(sorted(open_prs + awaiting), sorted(self.outputs["live"].split()))

    def test_finished_rounds_are_neither_counted_nor_live(self):
        merged = self._branches(3, 2)
        open_prs = self._branches(1, 48)
        api = _PullsStub(open_heads=open_prs, heads_with_prs=merged)
        self.assertEqual(("true", "due"), self._plan(api))
        self.assertEqual(open_prs, self.outputs["live"].split())

    def test_the_default_is_one_round(self):
        open_prs = self._branches(1, 48)
        api = _PullsStub(open_heads=open_prs)
        self.addCleanup(api.close)
        self.assertEqual(("false", "pr-open"),
                         self._decide(prefix=self.PREFIX, interval="0", grace="24", api=api))

    def test_no_round_in_progress_reports_nothing_live(self):
        self.assertEqual(("true", "first-run"), self._plan(_PullsStub()))
        self.assertEqual(("0", ""), (self.outputs["rounds"], self.outputs["live"]))


class BranchFamilyTests(_GateTestBase):
    """One limit over a family of branches, as the planning jobs apply it.

    The planning jobs bound every ``project/`` branch in progress together,
    whichever job created it: a task round on ``project/task-`` and a planning
    round on ``project/plan-`` each take one place. The prefix is then the
    family's, and the time stamp follows the job's own part of the name.
    """

    def _family(self, api, limit="5"):
        self.addCleanup(api.close)
        return self._decide(prefix="project/", interval="0", grace="24", api=api,
                            extra={"MAX_ROUNDS": limit})

    def _named(self, *names):
        for name in names:
            self._branch(name)
        return list(names)

    def test_open_prs_of_every_kind_in_the_family_count(self):
        tasks = self._named(*["project/task-" + _full_stamp(48 + i) for i in range(3)])
        plans = self._named("project/plan-" + _full_stamp(60),
                            "project/plan-" + _full_stamp(70) + "-fleet-monitoring")
        self.assertEqual(("false", "pr-open"),
                         self._family(_PullsStub(open_heads=tasks + plans)))

    def test_a_young_branch_of_either_kind_counts_before_its_pr_exists(self):
        open_prs = self._named(*["project/task-" + _full_stamp(48 + i) for i in range(3)])
        young = self._named("project/task-" + _full_stamp(1),
                            "project/plan-" + _full_stamp(2) + "-fleet-monitoring")
        self.assertEqual(("false", "awaiting-pr"),
                         self._family(_PullsStub(open_heads=open_prs)))
        self.assertEqual("5", self.outputs["rounds"])
        self.assertEqual(sorted(open_prs + young), sorted(self.outputs["live"].split()))

    def test_an_old_branch_without_an_open_pr_is_abandoned_and_frees_its_place(self):
        open_prs = self._named(*["project/task-" + _full_stamp(48 + i) for i in range(4)])
        self._named("project/task-" + _full_stamp(30), "project/plan-" + _full_stamp(200))
        self.assertEqual(("true", "due"), self._family(_PullsStub(open_heads=open_prs)))
        self.assertEqual("4", self.outputs["rounds"])

    def test_branches_outside_the_family_take_no_place(self):
        others = self._named("qa/docs-" + _full_stamp(1), "feature/project-" + _full_stamp(1))
        self.assertEqual(("true", "first-run"),
                         self._family(_PullsStub(open_heads=others), limit="1"))
        self.assertEqual("0", self.outputs["rounds"])

    def test_a_family_with_dated_branches_is_not_reported_as_undated(self):
        self._named("project/task-" + _full_stamp(300))
        decision = self._family(_PullsStub())
        self.assertEqual(("true", "due"), decision)


class BacklogConditionTests(_GateTestBase):
    """Condition 4: with CHECK_BACKLOG on, a full open-PR backlog holds the job off.

    The count comes from ``open-pr-backlog.sh``, which asks ``gh``; a fake
    ``gh`` on the PATH answers with a fixed count, or fails.
    """

    def _gh(self, script):
        bin_dir = os.path.join(self.tmp, "bin")
        os.makedirs(bin_dir, exist_ok=True)
        fake = os.path.join(bin_dir, "gh")
        with open(fake, "w") as f:
            f.write("#!/usr/bin/env bash\n" + script)
        os.chmod(fake, 0o755)
        return bin_dir

    def _check(self, open_prs=None, limit="7", **kwargs):
        script = "echo %d\n" % open_prs if open_prs is not None else "exit 1\n"
        extra = {"CHECK_BACKLOG": "true", "MAX_OPEN_PRS": limit,
                 "PATH": self._gh(script) + os.pathsep + os.environ.get("PATH", "")}
        return self._decide(extra=extra, **kwargs)

    def test_room_in_the_backlog_runs(self):
        self.assertEqual(("true", "first-run"), self._check(open_prs=7))

    def test_a_full_backlog_holds_the_job_off(self):
        self.assertEqual(("false", "backlog-full"), self._check(open_prs=8))

    def test_an_uncountable_backlog_holds_the_job_off(self):
        self.assertEqual(("false", "backlog-query-failed"), self._check())

    def test_the_backlog_applies_to_the_interval_override(self):
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("false", "backlog-full"),
                         self._check(open_prs=8, ignore_interval="true"))

    def test_a_job_that_is_not_due_reports_the_interval_not_the_backlog(self):
        self._branch("qa/docs-%s-010101" % _stamp(1))
        self.assertEqual(("false", "too-recent"), self._check(open_prs=8))

    def test_force_ignores_the_backlog(self):
        self.assertEqual(("true", "forced"), self._check(open_prs=50, force="true"))

    def test_the_condition_is_off_by_default(self):
        extra = {"MAX_OPEN_PRS": "7",
                 "PATH": self._gh("exit 1\n") + os.pathsep + os.environ.get("PATH", "")}
        self.assertEqual(("true", "first-run"), self._decide(extra=extra))


class AutonomyRoundCadenceTests(_GateTestBase):
    """The agent-autonomy round runs every 8 days, which GitHub cron cannot say.

    Master Agent Dispatch is evaluated hourly and on every merge; the round's
    interval is the min-interval-days its caller passes to this gate, read here
    from the workflow itself so the test drives the gate with the value the
    round actually runs with. A round 7 days old must hold the next one off
    (a weekly cadence would not), and one 8 days old must let it start."""

    _PREFIX = "qa/autonomy-"

    def setUp(self):
        super().setUp()
        import yaml
        workflow = os.path.join(_REPO_ROOT, ".github", "workflows",
                                "master-agent-dispatch.yaml")
        with open(workflow) as f:
            caller = yaml.safe_load(f)["jobs"]["autonomy-qa"]
        self.interval = str(caller["with"]["min-interval-days"])

    def test_the_round_interval_is_eight_days(self):
        self.assertEqual("8", self.interval)

    def test_the_first_round_starts(self):
        self.assertEqual(("true", "first-run"),
                         self._decide(prefix=self._PREFIX, interval=self.interval))

    def test_a_round_seven_days_old_holds_the_next_off(self):
        self._branch(self._PREFIX + "%s-010101" % _stamp(7))
        self.assertEqual(("false", "too-recent"),
                         self._decide(prefix=self._PREFIX, interval=self.interval))

    def test_a_round_eight_days_old_lets_the_next_start(self):
        self._branch(self._PREFIX + "%s-010101" % _stamp(8))
        self.assertEqual(("true", "due"),
                         self._decide(prefix=self._PREFIX, interval=self.interval))

    def test_a_manual_run_may_lift_only_the_interval(self):
        self._branch(self._PREFIX + "%s-010101" % _stamp(1))
        self.assertEqual(("true", "interval-ignored"),
                         self._decide(prefix=self._PREFIX, interval=self.interval,
                                      ignore_interval="true"))

    def test_another_rounds_branches_do_not_set_its_cadence(self):
        self._branch("qa/security-%s-010101" % _stamp(0))
        self.assertEqual(("true", "first-run"),
                         self._decide(prefix=self._PREFIX, interval=self.interval))


if __name__ == "__main__":
    unittest.main()
