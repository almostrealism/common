"""The pull request labeller's conflict-resolution-in-flight state.

A dirty pull request normally reads ``ci: needs attention``. When a
conflict-resolution job has been dispatched for its head commit — recorded by
the ``conflict-resolution`` commit status ``dispatch-conflict-resolution.py``
sets — it is a fix in progress (``ci: auto-fix``) instead. These tests cover
``conflict_resolving`` and ``derive`` for that state, and the ``Config`` switch
that disables it. Kept out of ``test_pr_status_labels.py`` because that file is
already near the line cap; it loads the same module the same way.
"""
import datetime
import importlib.util
import os
import unittest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
_spec = importlib.util.spec_from_file_location(
    "pr_status_labels", os.path.join(ROOT, "tools", "ci", "pr-status-labels.py"))
labels = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(labels)

NOW = datetime.datetime(2026, 11, 14, 12, 0, tzinfo=datetime.timezone.utc)


def stamp(minutes_ago):
    return (NOW - datetime.timedelta(minutes=minutes_ago)).strftime(
        "%Y-%m-%dT%H:%M:%SZ")


def run(event, conclusion="success"):
    return {"id": 1, "event": event, "status": "completed",
            "conclusion": conclusion, "run_attempt": 1,
            "created_at": stamp(35), "run_started_at": stamp(25),
            "updated_at": stamp(5), "head_branch": "feature/x"}


def check(name, conclusion):
    return {"id": 10 ** 6, "name": name, "conclusion": conclusion,
            "status": "completed", "started_at": stamp(5)}


def status(context, state):
    return {"context": context, "state": state}


class ConflictResolvingTests(unittest.TestCase):
    def test_a_pending_conflict_status_is_in_flight(self):
        self.assertTrue(labels.conflict_resolving(
            [status(labels.CONFLICT_STATUS, "pending")]))

    def test_a_failed_conflict_status_is_not_in_flight(self):
        self.assertFalse(labels.conflict_resolving(
            [status(labels.CONFLICT_STATUS, "failure")]))

    def test_only_the_newest_of_the_context_counts(self):
        # Statuses are newest first; a pending newest overrides an older failure.
        self.assertTrue(labels.conflict_resolving(
            [status(labels.CONFLICT_STATUS, "pending"),
             status(labels.CONFLICT_STATUS, "failure")]))

    def test_no_conflict_status_is_not_in_flight(self):
        self.assertFalse(labels.conflict_resolving(
            [status(labels.CAP_STATUS, "failure")]))

    def test_an_empty_conflict_context_disables_the_reading(self):
        disabled = labels.Config(conflict_status="")
        self.assertFalse(labels.conflict_resolving(
            [status(labels.CONFLICT_STATUS, "pending")], disabled))


class DeriveConflictStateTests(unittest.TestCase):
    """A dirty pull request is ci: auto-fix while a conflict job is in flight,
    and ci: needs attention otherwise — on both the test-run and the
    expect_test_run=False validate-run paths."""

    def _facts(self, extra):
        base = {"pr": {"number": 7, "mergeable_state": "dirty"},
                "check_runs": [check("All Checks", "success"),
                               check("Test Checks", "success")]}
        base.update(extra)
        return base

    def test_a_dirty_test_run_with_a_conflict_job_is_auto_fix(self):
        state = labels.derive(
            self._facts({"test_run": run("deployment"),
                         "conflict_resolving": True}), NOW)
        self.assertEqual(labels.AUTO_FIX, state[0])

    def test_a_dirty_test_run_without_a_conflict_job_needs_attention(self):
        state = labels.derive(
            self._facts({"test_run": run("deployment"),
                         "conflict_resolving": False}), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])

    def test_a_dirty_validate_only_run_with_a_conflict_job_is_auto_fix(self):
        config = labels.Config(expect_test_run=False)
        state = labels.derive(
            self._facts({"validate_run": run("pull_request"),
                         "conflict_resolving": True}), NOW, config)
        self.assertEqual(labels.AUTO_FIX, state[0])

    def test_a_dirty_validate_only_run_without_a_conflict_job_needs_attention(self):
        config = labels.Config(expect_test_run=False)
        state = labels.derive(
            self._facts({"validate_run": run("pull_request"),
                         "conflict_resolving": False}), NOW, config)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])

    def test_a_dirty_head_with_no_run_and_a_conflict_job_is_auto_fix(self):
        """The conflict-resolution feature's own case: a dirty head gets no run,
        so without this it fell through to ci: validating while an agent worked."""
        state = labels.derive(
            self._facts({"pr": {"number": 7, "mergeable_state": "dirty",
                                 "updated_at": stamp(5)},
                         "conflict_resolving": True}), NOW)
        self.assertEqual(labels.AUTO_FIX, state[0])

    def test_a_dirty_head_with_no_run_and_no_conflict_job_needs_attention(self):
        """A dirty head with no run and no conflict job in flight reads
        ci: needs attention, not ci: validating: GitHub builds no trial-merge
        run for a dirty head, so there is no run to wait on."""
        state = labels.derive(
            self._facts({"pr": {"number": 7, "mergeable_state": "dirty",
                                 "updated_at": stamp(5)},
                         "conflict_resolving": False}), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertEqual("merge conflict with the base", state[2])


class ConfigConflictStatusTests(unittest.TestCase):
    def test_from_env_reads_the_conflict_status(self):
        config = labels.Config.from_env({"CONFLICT_STATUS": "merge-conflict"})
        self.assertEqual("merge-conflict", config.conflict_status)

    def test_from_env_can_disable_the_conflict_status(self):
        config = labels.Config.from_env({"CONFLICT_STATUS": ""})
        self.assertEqual("", config.conflict_status)

    def test_default_conflict_status(self):
        self.assertEqual("conflict-resolution", labels.Config().conflict_status)


if __name__ == "__main__":
    unittest.main()
