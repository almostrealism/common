"""Tests for companion-sync.py.

Loaded by file location (the script's name has a hyphen). ``restart`` takes an
injected reader for the owning repository and one per companion repository, so
each guard — fork, remediation cap, no companion branch, no or running validate
run, current, already restarted, superseded head — and the restart itself are
driven with recorded-shaped payloads and fakes, with no network.
"""
import importlib.util
import os
import unittest

_CI_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "ci")
_spec = importlib.util.spec_from_file_location(
    "companion_sync", os.path.join(_CI_DIR, "companion-sync.py"))
sync = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(sync)

OWNER = "owner/app"
COMPANION = "owner/framework"
CONFIG = {"workflow_file": "ci.yml", "validate_event": "pull_request",
          "test_event": "deployment", "record_status": sync.RECORD_STATUS,
          "sync_status": sync.SYNC_STATUS}


def pr(branch="feature", sha="head1", full_name=OWNER, number=1):
    return {"number": number,
            "head": {"ref": branch, "sha": sha,
                     "repo": {"full_name": full_name}}}


def run(run_id, event="pull_request", status="completed",
        started="2026-12-13T08:00:00Z", branch="feature"):
    return {"id": run_id, "event": event, "status": status,
            "conclusion": "success" if status == "completed" else None,
            "head_branch": branch, "created_at": started,
            "run_started_at": started}


def status(context, description="", state="success",
           created="2026-12-13T09:00:00Z"):
    return {"context": context, "description": description, "state": state,
            "created_at": created}


class FakeOwner:
    def __init__(self, pulls, runs=(), statuses=(), head=None):
        self.repo = OWNER
        self.pulls = pulls
        self.runs = list(runs)
        self.statuses_list = list(statuses)
        self.head = head
        self.set_statuses = []
        self.cancelled = []
        self.reran = []

    def open_pulls(self):
        return self.pulls

    def statuses(self, sha):
        return self.statuses_list

    def workflow_runs(self, workflow_file, sha):
        return self.runs

    def pull_head(self, number):
        return self.head or self.pulls[0]["head"]["sha"]

    def set_status(self, sha, context, state, description, target_url=""):
        self.set_statuses.append((sha, context, state, description))

    def cancel_run(self, run_id):
        self.cancelled.append(run_id)

    def rerun(self, run_id):
        self.reran.append(run_id)


class FakeCompanion:
    def __init__(self, head="new1", date="2026-12-13T10:00:00Z"):
        self.head = head
        self.date = date

    def branch_head(self, branch):
        return self.head

    def commit_date(self, sha):
        return self.date


def restart(owner, companion=None, dry_run=False):
    companions = {COMPANION: companion or FakeCompanion()}
    return sync.restart(owner, companions, CONFIG, log=lambda *a: None,
                        dry_run=dry_run)


def reasons(summary):
    return {entry["branch"]: entry["reason"] for entry in summary["skipped"]}


def recorded(sha):
    return status(sync.RECORD_STATUS, "%s@%s" % (COMPANION, sha),
                  created="2026-12-13T08:00:05Z")


def marked(sha):
    return status(sync.SYNC_STATUS, sync.marker_description({COMPANION: sha}))


class RestartTest(unittest.TestCase):

    def test_a_companion_newer_than_the_record_restarts_the_validate_run(self):
        owner = FakeOwner([pr()], runs=[run(11)], statuses=[recorded("old1")])
        summary = restart(owner)
        self.assertEqual(["feature"], summary["restarted"])
        self.assertEqual([11], owner.reran)
        self.assertEqual(
            [("head1", sync.SYNC_STATUS, "success",
              sync.marker_description({COMPANION: "new1"}))],
            owner.set_statuses)

    def test_a_running_test_run_of_old_companion_code_is_cancelled(self):
        owner = FakeOwner([pr()], runs=[run(11), run(12, "deployment",
                                                     "in_progress")],
                          statuses=[recorded("old1")])
        restart(owner)
        self.assertEqual([12], owner.cancelled)
        self.assertEqual([11], owner.reran)

    def test_a_record_matching_every_companion_is_current(self):
        owner = FakeOwner([pr()], runs=[run(11)], statuses=[recorded("new1")])
        summary = restart(owner)
        self.assertEqual("current", reasons(summary)["feature"])
        self.assertEqual([], owner.reran)

    def test_without_a_record_a_commit_after_the_last_run_is_new(self):
        owner = FakeOwner([pr()], runs=[run(11)])
        summary = restart(owner, FakeCompanion(date="2026-12-13T10:00:00Z"))
        self.assertEqual(["feature"], summary["restarted"])

    def test_without_a_record_a_commit_before_the_last_run_is_current(self):
        owner = FakeOwner([pr()], runs=[run(11), run(12, "deployment",
                                                     started="2026-12-13T11:00:00Z")])
        summary = restart(owner, FakeCompanion(date="2026-12-13T10:00:00Z"))
        self.assertEqual("current", reasons(summary)["feature"])

    def test_a_restart_is_made_once_per_companion_commit(self):
        # The restarted validate run started after the companion-sync status
        # but recorded nothing new (say it could not): no second restart.
        owner = FakeOwner(
            [pr()], runs=[run(11, started="2026-12-13T09:30:00Z")],
            statuses=[marked("new1"),
                      recorded("old1")])
        summary = restart(owner)
        self.assertEqual("already-restarted", reasons(summary)["feature"])
        self.assertEqual([], owner.reran)

    def test_a_marked_restart_whose_rerun_never_started_is_retried(self):
        owner = FakeOwner(
            [pr()], runs=[run(11, started="2026-12-13T08:00:00Z")],
            statuses=[marked("new1"),
                      recorded("old1")])
        summary = restart(owner)
        self.assertEqual(["feature"], summary["restarted"])
        self.assertEqual([11], owner.reran)
        self.assertEqual([], owner.set_statuses)

    def test_a_newer_companion_commit_restarts_again(self):
        owner = FakeOwner(
            [pr()], runs=[run(11, started="2026-12-13T09:30:00Z")],
            statuses=[marked("new1"),
                      recorded("new1")])
        summary = restart(owner, FakeCompanion(head="new2"))
        self.assertEqual(["feature"], summary["restarted"])

    def test_a_fork_is_skipped(self):
        owner = FakeOwner([pr(full_name="someone/app")], runs=[run(11)])
        self.assertEqual("fork", reasons(restart(owner))["feature"])

    def test_a_head_at_the_remediation_cap_is_skipped(self):
        owner = FakeOwner([pr()], runs=[run(11)],
                          statuses=[status(sync.CAP_STATUS, state="failure"),
                                    recorded("old1")])
        self.assertEqual("remediation-cap", reasons(restart(owner))["feature"])
        self.assertEqual([], owner.reran)

    def test_a_branch_without_a_companion_is_not_a_pair(self):
        owner = FakeOwner([pr()], runs=[run(11)])
        summary = restart(owner, FakeCompanion(head=None))
        self.assertEqual("no-companion", reasons(summary)["feature"])

    def test_no_validate_run_is_skipped(self):
        owner = FakeOwner([pr()], runs=[run(12, "deployment")])
        self.assertEqual("no-validate-run", reasons(restart(owner))["feature"])

    def test_a_running_validate_run_is_left_alone(self):
        owner = FakeOwner([pr()], runs=[run(11, status="in_progress")],
                          statuses=[recorded("old1")])
        self.assertEqual("validate-in-progress",
                         reasons(restart(owner))["feature"])

    def test_runs_of_another_branch_are_ignored(self):
        owner = FakeOwner([pr()], runs=[run(11, branch="other")],
                          statuses=[recorded("old1")])
        self.assertEqual("no-validate-run", reasons(restart(owner))["feature"])

    def test_a_superseded_head_is_left_to_its_own_pipeline(self):
        owner = FakeOwner([pr()], runs=[run(11)], statuses=[recorded("old1")],
                          head="head2")
        self.assertEqual("superseded", reasons(restart(owner))["feature"])
        self.assertEqual([], owner.reran)
        self.assertEqual([], owner.set_statuses)

    def test_a_dry_run_changes_nothing(self):
        owner = FakeOwner([pr()], runs=[run(11)], statuses=[recorded("old1")])
        summary = restart(owner, dry_run=True)
        self.assertEqual(["feature"], summary["restarted"])
        self.assertEqual([], owner.reran)
        self.assertEqual([], owner.set_statuses)


class RecordTest(unittest.TestCase):

    def test_parse_record_reads_every_companion(self):
        self.assertEqual({"a/b": "1", "c/d": "2"},
                         sync.parse_record("a/b@1 c/d@2 noise"))

    def test_the_record_round_trips_through_its_format(self):
        commits = {"a/b": "1" * 40, "owner/framework": "2" * 40}
        self.assertEqual(commits, sync.parse_record(sync.format_commits(commits)))

    def test_two_companions_fit_one_status_description(self):
        commits = {"almostrealism/framework": "1" * 40,
                   "almostrealism/rendering": "2" * 40}
        self.assertLessEqual(
            len("Restarted: " + sync.format_commits(commits)), 140)


class MarkerTest(unittest.TestCase):
    """The restart guard must survive the 140-character cut ``set_status``
    applies to every description."""

    THREE = {"almostrealism/framework": "1" * 40,
             "almostrealism/rendering": "2" * 40,
             "almostrealism/companion": "3" * 40}

    def test_a_truncated_marker_for_three_companions_is_recognised(self):
        description = sync.marker_description(self.THREE)[:140]
        self.assertGreater(len(sync.marker_description(self.THREE)), 140)
        self.assertEqual(sync.sync_key(self.THREE), sync.marked_key(description))

    def test_a_restart_for_three_companions_is_made_once(self):
        companions = {name: FakeCompanion(head=sha)
                      for name, sha in self.THREE.items()}
        owner = FakeOwner(
            [pr()], runs=[run(11, started="2026-12-13T09:30:00Z")],
            statuses=[status(sync.SYNC_STATUS,
                             sync.marker_description(self.THREE)[:140])])
        summary = sync.restart(owner, companions, CONFIG, log=lambda *a: None)
        self.assertEqual("already-restarted", reasons(summary)["feature"])
        self.assertEqual([], owner.reran)

    def test_a_different_commit_set_has_a_different_key(self):
        subset = dict(list(self.THREE.items())[:2])
        self.assertNotEqual(sync.sync_key(self.THREE), sync.sync_key(subset))

    def test_a_description_without_a_key_marks_nothing(self):
        self.assertIsNone(sync.marked_key("Restarted: a/b@1"))


class ReusableWorkflowTest(unittest.TestCase):
    """companion-sync-run.yaml runs only the framework's script, from its own
    checkout, and is only ever called."""

    def setUp(self):
        import yaml
        path = os.path.join(_CI_DIR, "..", "..", ".github", "workflows",
                            "companion-sync-run.yaml")
        with open(path) as handle:
            self.workflow = yaml.safe_load(handle)
        self.steps = self.workflow["jobs"]["sync"]["steps"]

    def test_it_is_only_called(self):
        # YAML 1.1 reads the unquoted key `on` as True.
        self.assertEqual(["workflow_call"], list(self.workflow[True]))

    def test_the_script_runs_from_the_pinned_framework_checkout(self):
        checkout = self.steps[0]["with"]
        self.assertEqual("${{ inputs.framework-repository }}", checkout["repository"])
        self.assertEqual("${{ inputs.framework-ref }}", checkout["ref"])
        self.assertIs(False, checkout["persist-credentials"])
        self.assertIn(".companion-sync-framework/tools/ci/companion-sync.py",
                      self.steps[1]["run"])

    def test_the_controller_secret_is_optional(self):
        secrets = self.workflow[True]["workflow_call"]["secrets"]
        self.assertIs(False, secrets["FLOWTREE_CF_ACCESS_CLIENT_SECRET"]["required"])
        self.assertEqual("${{ secrets.FLOWTREE_CF_ACCESS_CLIENT_SECRET }}",
                         self.steps[1]["env"]["CF_ACCESS_CLIENT_SECRET"])


class MainTest(unittest.TestCase):

    def test_no_controller_credentials_restarts_nothing(self):
        env = {"REPO": OWNER, "GH_TOKEN": "t", "COMPANION_REPOS": COMPANION,
               "WORKFLOW_FILE": "ci.yml"}
        saved = dict(os.environ)
        try:
            os.environ.clear()
            os.environ.update(env)
            self.assertEqual(0, sync.main([]))
        finally:
            os.environ.clear()
            os.environ.update(saved)


if __name__ == "__main__":
    unittest.main()
