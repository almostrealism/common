"""Tests for the ready-slot guards in the tracker tools.

The tracker refuses a write that would give a workstream a second open, ready
linked task; the tools pass that refusal through as an ordinary tool error.
Placing a task in the ready slot of a workstream whose branch already has a
merged pull request is refused by the tools themselves, since only ar-manager
can ask GitHub, unless the caller passes ``allow_merged_branch``.
"""

import io
import json
import os
import sys
import unittest
import uuid
from unittest.mock import patch
from urllib.error import HTTPError

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import tracker_client  # noqa: E402


_WORKSTREAM = {"workstreamId": "ws-1", "defaultBranch": "feature/stage-a",
               "baseBranch": "master", "repoUrl": "git@github.com:org/app.git"}


def _merged(number=41):
    """A ``_find_pr_by_branch`` result naming a merged pull request."""
    return {"ok": True, "found": True, "pr": {"number": number, "merged_at": "2026-12-01"}}


class _ReadySlotToolTestBase(unittest.TestCase):
    """A person caller (no job binding) whose workstream lookups and GitHub
    lookups are stubbed."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id=None, job_id=None)
        server._request_workstream_id.set(None)
        patches = {
            "find": patch.object(server, "_find_workstream", return_value=dict(_WORKSTREAM)),
            "resolve": patch.object(server, "_resolve_github_repo",
                                    return_value=("org", "app", "feature/stage-a", None)),
            "prs": patch.object(server, "_find_pr_by_branch",
                                return_value={"ok": True, "found": False}),
            "post": patch.object(server, "_tracker_post",
                                 return_value={"ok": True, "task": {"id": "t2"}}),
            "put": patch.object(server, "_tracker_put",
                                return_value={"ok": True, "task": {"id": "t1"}}),
            "get": patch.object(server, "_tracker_get"),
        }
        self.patchers = patches
        self.mocks = {name: p.start() for name, p in patches.items()}
        self.addCleanup(patch.stopall)

    def _stored(self, **fields):
        task = {"id": "t1", "title": "T", "status": "open", "stage": "backlog",
                "workstream_id": None, "workspace_id": "W1", "source": "person"}
        task.update(fields)
        self.mocks["get"].return_value = {"ok": True, "task": task}


class TestMergedBranchGuard(_ReadySlotToolTestBase):
    """A ready task is not linked to a branch whose pull request has merged."""

    def test_creating_a_ready_task_on_a_merged_branch_is_refused(self):
        self.mocks["prs"].return_value = _merged()
        result = server.tracker_create_task("stage B", workstream_id="ws-1", stage="ready")
        self.assertFalse(result["ok"])
        self.assertIn("#41", result["error"])
        self.assertIn("allow_merged_branch", result["error"])
        self.mocks["prs"].assert_called_once_with("org", "app", "feature/stage-a",
                                                  state="merged")
        self.mocks["post"].assert_not_called()

    def test_the_override_links_it_anyway(self):
        self.mocks["prs"].return_value = _merged()
        result = server.tracker_create_task("stage B", workstream_id="ws-1", stage="ready",
                                            allow_merged_branch=True)
        self.assertTrue(result["ok"])
        self.mocks["prs"].assert_not_called()
        self.assertEqual("ws-1", self.mocks["post"].call_args[0][1]["workstream_id"])

    def test_an_unmerged_branch_is_linked(self):
        result = server.tracker_create_task("stage B", workstream_id="ws-1", stage="ready")
        self.assertTrue(result["ok"])
        self.mocks["post"].assert_called_once()

    def test_a_backlog_task_is_linked_without_a_lookup(self):
        self.mocks["prs"].return_value = _merged()
        self.assertTrue(server.tracker_create_task("stage B", workstream_id="ws-1")["ok"])
        self.mocks["prs"].assert_not_called()

    def test_a_failed_lookup_is_refused(self):
        self.mocks["prs"].return_value = {"ok": False, "error": "GitHub unreachable"}
        result = server.tracker_create_task("stage B", workstream_id="ws-1", stage="ready")
        self.assertFalse(result["ok"])
        self.assertIn("GitHub unreachable", result["error"])
        self.mocks["post"].assert_not_called()

    def test_workstreams_close_out_skips_are_not_checked(self):
        self.mocks["prs"].return_value = _merged()
        for workstream in ({**_WORKSTREAM, "kind": "orchestrator"},
                           {**_WORKSTREAM, "defaultBranch": "master"}):
            with self.subTest(workstream=workstream):
                self.mocks["find"].return_value = workstream
                result = server.tracker_create_task("t", workstream_id="ws-1", stage="ready")
                self.assertTrue(result["ok"])
        self.mocks["prs"].assert_not_called()

    def test_a_workstream_the_controller_does_not_know_is_refused(self):
        """An id the controller does not know is refused, in any stage, with the
        real workstream that shares its prefix; nothing is written."""
        real = str(uuid.uuid4())
        invented = real[:9] + ("ad87" if real[9:13] != "ad87" else "be98") + real[13:]
        self.mocks["find"].return_value = None
        with patch.object(server, "_controller_get",
                          return_value=[{"workstreamId": real}]):
            for stage in ("ready", "backlog"):
                with self.subTest(stage=stage):
                    result = server.tracker_create_task("t", workstream_id=invented,
                                                        stage=stage)
                    self.assertFalse(result["ok"])
                    self.assertEqual("unknown-id", result["refusal"])
                    self.assertIn(f"unknown workstream id {invented}", result["error"])
                    self.assertEqual([real], result["matches"])
            self._stored()
            result = server.tracker_update_task("t1", workstream_id=invented)
            self.assertFalse(result["ok"])
            self.assertIn(real, result["error"])
            result = server.tracker_update_task("t1", workstream_id=real[:8])
            self.assertIn("is a prefix", result["error"])
        self.mocks["post"].assert_not_called()
        self.mocks["put"].assert_not_called()

    def test_each_update_that_fills_the_slot_is_checked(self):
        self.mocks["prs"].return_value = _merged()
        for stored, change in (
                ({"stage": "ready"}, {"workstream_id": "ws-1"}),
                ({"workstream_id": "ws-1"}, {"stage": "ready"}),
                ({"workstream_id": "ws-1", "stage": "ready", "status": "closed"},
                 {"status": "open"})):
            with self.subTest(change=change):
                self._stored(**stored)
                result = server.tracker_update_task("t1", **change)
                self.assertFalse(result["ok"])
                self.assertIn("#41", result["error"])
        self.mocks["put"].assert_not_called()
        self._stored(stage="ready")
        result = server.tracker_update_task("t1", workstream_id="ws-1",
                                            allow_merged_branch=True)
        self.assertTrue(result["ok"])

    def test_editing_the_task_already_in_the_slot_is_not_checked(self):
        self.mocks["prs"].return_value = _merged()
        self._stored(stage="ready", workstream_id="ws-1")
        self.assertTrue(server.tracker_update_task("t1", description="notes")["ok"])
        self.mocks["prs"].assert_not_called()

    def test_unlinking_the_task_in_the_slot_is_not_checked(self):
        self.mocks["prs"].return_value = _merged()
        self._stored(stage="ready", workstream_id="ws-1")
        self.assertTrue(server.tracker_update_task("t1", workstream_id="null")["ok"])
        self.mocks["prs"].assert_not_called()
        self.assertIsNone(self.mocks["put"].call_args[0][1]["workstream_id"])

    def test_only_a_planner_may_override_the_merged_branch_refusal(self):
        self.mocks["prs"].return_value = _merged()
        server._set_token_context(workstream_id="ws-2", job_id="job-2")
        with patch.object(server, "_is_tracker_planner", return_value=False), \
                patch("tracker_tools._require_project_in_scope", return_value=None):
            result = server.tracker_create_task("stage B", project_id="p1",
                                                allow_merged_branch=True)
        self.assertFalse(result["ok"])
        self.assertIn("allow_merged_branch", result["error"])
        self.assertIn("planner", result["error"])
        self.mocks["post"].assert_not_called()
        self.mocks["prs"].assert_not_called()


class TestReadySlotRefusalPassesThrough(_ReadySlotToolTestBase):
    """The tracker's 409 refusal reaches the caller as a normal tool error."""

    def _conflict(self):
        body = json.dumps({"ok": False, "error": "Workstream 'ws-1' already has an open, "
                                                 "ready task linked to it: 't0'",
                           "workstream_id": "ws-1", "ready_task_id": "t0"}).encode()
        return HTTPError("http://tracker/v1/tasks", 409, "Conflict", {}, io.BytesIO(body))

    def test_create_and_update_return_the_refusal(self):
        self.patchers["post"].stop()
        self.patchers["put"].stop()
        self._stored(stage="ready")
        with patch.object(tracker_client, "urlopen", side_effect=self._conflict()):
            created = server.tracker_create_task("stage B", workstream_id="ws-1",
                                                 stage="ready")
        with patch.object(tracker_client, "urlopen", side_effect=self._conflict()):
            updated = server.tracker_update_task("t1", workstream_id="ws-1")
        for result in (created, updated):
            self.assertFalse(result["ok"])
            self.assertEqual("t0", result["ready_task_id"])
            self.assertIn("already has an open, ready task", result["error"])


if __name__ == "__main__":
    unittest.main()
