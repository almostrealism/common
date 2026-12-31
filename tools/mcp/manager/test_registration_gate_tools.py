"""Tests for the ar-manager half of the workstream registration gate.

The controller decides and records; ar-manager's part is to stamp every
registration it forwards with the verified caller identity (so a caller cannot
slip past the gate by leaving it out), to forward the justification, token and
statement verbatim, to refuse creating a workstream as a side effect of a
submission, and to refuse linking a tracker task to a second open workstream.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402


JUSTIFICATION = (
    "The existing workstream is a docs/plan branch and cannot carry ci/ changes, "
    "so the first implementation steps need their own workstream."
)


class TestRegisterForwardsTheGateFields(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id=None, job_id=None)
        server._request_workstream_id.set(None)

    @patch.object(server, "_controller_post")
    def test_second_call_forwards_token_and_statement(self, mock_post):
        mock_post.return_value = {"ok": True, "workstreamId": "ws-new"}
        server.workstream_register(
            default_branch="ci/hpc-enforcement-bootstrap", justification=JUSTIFICATION,
            confirmation_token=" tok ", checked_workstreams=" ws-1 is not the home because ... ")
        payload = mock_post.call_args[0][1]
        self.assertEqual(JUSTIFICATION, payload["justification"])
        self.assertEqual("tok", payload["confirmationToken"])
        self.assertEqual("ws-1 is not the home because ...", payload["checkedStatement"])
        self.assertTrue(payload["registrationCaller"].startswith("ar-manager:"))

    @patch.object(server, "_controller_post")
    def test_first_call_omits_token_and_statement(self, mock_post):
        mock_post.return_value = {"ok": True, "workstreamId": "ws-new"}
        server.workstream_register(default_branch="feature/x", justification=JUSTIFICATION)
        payload = mock_post.call_args[0][1]
        self.assertNotIn("confirmationToken", payload)
        self.assertNotIn("checkedStatement", payload)
        self.assertIn("registrationCaller", payload)

    @patch.object(server, "_controller_post")
    def test_confirmation_refusal_is_passed_through_with_instructions(self, mock_post):
        mock_post.return_value = {
            "ok": False, "refusal": "confirmation-required", "error": "Not registered yet.",
            "justification": JUSTIFICATION, "confirmationToken": "tok",
            "mustAccountFor": ["ws-1"], "ownerNotified": True,
            "ownerAnnouncement": "You MUST also tell the owner about it in your own reply."}
        result = server.workstream_register(default_branch="ci/x", justification=JUSTIFICATION)
        self.assertFalse(result["ok"])
        self.assertEqual("tok", result["confirmationToken"])
        self.assertEqual(["ws-1"], result["mustAccountFor"])
        self.assertEqual("You MUST also tell the owner about it in your own reply.",
                         result["next_steps"][0])
        self.assertTrue(any("confirmation_token" in step for step in result["next_steps"]))

    @patch.object(server, "_controller_post")
    def test_duplicate_refusal_points_at_the_existing_workstream(self, mock_post):
        mock_post.return_value = {"ok": False, "refusal": "duplicate-work",
                                  "error": "Refused: this work already has a home."}
        result = server.workstream_register(default_branch="ci/x", justification=JUSTIFICATION)
        self.assertFalse(result["ok"])
        self.assertTrue(any("workstream_update_config(default_branch=...)" in step
                            for step in result["next_steps"]))

    @patch.object(server, "_controller_post")
    def test_cap_refusal_says_to_archive(self, mock_post):
        mock_post.return_value = {"ok": False, "refusal": "workstream-cap", "error": "cap"}
        result = server.workstream_register(default_branch="ci/x", justification=JUSTIFICATION)
        self.assertFalse(result["ok"])
        self.assertTrue(any("workstream_archive" in step for step in result["next_steps"]))


class TestSubmitCannotCreateAWorkstream(unittest.TestCase):

    @patch.object(server, "_controller_post")
    def test_create_flag_is_stamped_with_the_caller(self, mock_post):
        """The stamp is what makes the controller refuse to register a
        workstream as a side effect of the submission."""
        _grant_all_scopes()
        mock_post.return_value = {"ok": True, "jobId": "job-1"}
        server.workstream_submit_task(
            prompt="Task", target_branch="feature/unregistered",
            repo_url="git@github.com:org/app.git", create_workstream_if_missing=True)
        payload = mock_post.call_args[0][1]
        self.assertTrue(payload["createWorkstreamIfMissing"])
        self.assertEqual(payload["submittedBy"], payload["registrationCaller"])


_OPEN = {"workstreamId": "ws-home", "defaultBranch": "project/hpc-design-enforcement",
         "repoUrl": "git@github.com:org/app.git"}
_SPLIT = {"workstreamId": "ws-split", "defaultBranch": "ci/hpc-enforcement-bootstrap",
          "repoUrl": "git@github.com:org/app.git"}


class TestTrackerRefusesASecondWorkstream(unittest.TestCase):
    """A person caller linking tasks; workstream lookups and tracker reads
    are stubbed."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id=None, job_id=None)
        server._request_workstream_id.set(None)
        self.workstreams = {"ws-home": dict(_OPEN), "ws-split": dict(_SPLIT)}
        self.tasks = {}
        patches = [
            patch.object(server, "_find_workstream", side_effect=self.workstreams.get),
            patch.object(server, "_tracker_get", side_effect=self._get),
            patch.object(server, "_tracker_put", return_value={"ok": True, "task": {}}),
            patch.object(server, "_tracker_post", return_value={"ok": True, "task": {}}),
            patch.object(server, "_find_pr_by_branch", return_value={"ok": True, "found": False}),
        ]
        self.mocks = [p.start() for p in patches]
        self.addCleanup(patch.stopall)

    def _get(self, path):
        if path.startswith("/v1/tasks?"):
            return {"ok": True, "tasks": [t for t in self.tasks.values() if t.get("status") == "open"]}
        task_id = path.rsplit("/", 1)[-1]
        if task_id in self.tasks:
            return {"ok": True, "task": dict(self.tasks[task_id])}
        return {"ok": False, "error": "not found"}

    def _task(self, task_id, **fields):
        self.tasks[task_id] = {"id": task_id, "status": "open", "stage": "backlog",
                               "project_id": "p1", "blocked_by": [], **fields}

    def test_relinking_a_task_of_an_open_workstream_is_refused(self):
        self._task("t1", workstream_id="ws-home")
        result = server.tracker_update_task("t1", workstream_id="ws-split")
        self.assertFalse(result["ok"])
        self.assertEqual("second-workstream", result["refusal"])
        self.assertIn("ws-home", result["error"])
        self.assertIn("workstream_update_config(default_branch=...)", result["error"])
        self.mocks[2].assert_not_called()

    def test_a_task_of_an_archived_workstream_may_move(self):
        self.workstreams["ws-split"]["archived"] = True
        self._task("t1", workstream_id="ws-split")
        result = server.tracker_update_task("t1", workstream_id="ws-home")
        self.assertTrue(result["ok"])

    def test_linking_beside_a_blocker_on_another_open_workstream_is_refused(self):
        self._task("t0", workstream_id="ws-home")
        result = server.tracker_create_task("stage two", project_id="p1",
                                            workstream_id="ws-split", blocked_by="t0")
        self.assertFalse(result["ok"])
        self.assertIn("a task it is blocked by (t0)", result["error"])
        self.mocks[3].assert_not_called()

    def test_linking_a_task_whose_dependent_lives_elsewhere_is_refused(self):
        self._task("t1")
        self._task("t2", workstream_id="ws-home", blocked_by=["t1"])
        result = server.tracker_update_task("t1", workstream_id="ws-split")
        self.assertFalse(result["ok"])
        self.assertIn("a task it blocks (t2)", result["error"])

    def test_linking_related_tasks_to_the_same_workstream_is_allowed(self):
        self._task("t0", workstream_id="ws-home")
        self._task("t1", blocked_by=["t0"])
        self.assertTrue(server.tracker_update_task("t1", workstream_id="ws-home")["ok"])


if __name__ == "__main__":
    unittest.main()
