"""Tests for conditional closes through ``tracker_update_task``.

An agent that closes a task always writes conditionally, so a person's reopen
that lands after the agent read the task is never overwritten: explicit
``expected_status`` / ``expected_revision`` are passed to the tracker, and
without them an agent's close is held to the record the tool read first. A
person's update, and an agent's update that does not close, are sent as before.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402


class _ConditionalCloseTestBase(unittest.TestCase):
    """A stored open task at revision 3, with the tracker's PUT stubbed."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id=None, job_id=None)
        server._request_workstream_id.set(None)
        self.task = {"id": "t1", "title": "T", "status": "open", "stage": "backlog",
                     "workstream_id": None, "workspace_id": "W1", "source": "person",
                     "revision": 3}
        self.put = patch.object(server, "_tracker_put",
                                return_value={"ok": True, "task": {"id": "t1"}}).start()
        patch.object(server, "_tracker_get",
                     return_value={"ok": True, "task": self.task}).start()
        self.addCleanup(patch.stopall)

    def _as_planner_agent(self):
        server._set_token_context(workstream_id="ws-triage", job_id="job-1")
        patch.object(server, "_is_tracker_planner", return_value=True).start()

    def _payload(self):
        self.put.assert_called_once()
        return self.put.call_args[0][1]


class TestAgentClose(_ConditionalCloseTestBase):

    def test_agent_close_is_held_to_the_record_it_read(self):
        self._as_planner_agent()
        server.tracker_update_task("t1", status="closed", description="Closed by triage")
        payload = self._payload()
        self.assertEqual("open", payload["expected_status"])
        self.assertEqual(3, payload["expected_revision"])

    def test_agent_close_passes_its_own_preconditions(self):
        self._as_planner_agent()
        server.tracker_update_task("t1", status="closed", expected_status="open",
                                   expected_revision=1)
        payload = self._payload()
        self.assertEqual("open", payload["expected_status"])
        self.assertEqual(1, payload["expected_revision"])

    def test_refusal_is_returned_to_the_agent(self):
        self._as_planner_agent()
        refusal = {"ok": False, "precondition_failed": True, "error": "changed",
                   "task": dict(self.task, revision=5)}
        self.put.return_value = refusal
        self.assertEqual(refusal, server.tracker_update_task("t1", status="closed",
                                                             expected_revision=3))

    def test_agent_update_that_does_not_close_is_unconditional(self):
        self._as_planner_agent()
        server.tracker_update_task("t1", description="note")
        payload = self._payload()
        self.assertNotIn("expected_status", payload)
        self.assertNotIn("expected_revision", payload)

    def test_tracker_without_revisions_still_gets_a_status_condition(self):
        self._as_planner_agent()
        del self.task["revision"]
        server.tracker_update_task("t1", status="closed")
        payload = self._payload()
        self.assertEqual("open", payload["expected_status"])
        self.assertNotIn("expected_revision", payload)


class TestPersonUpdate(_ConditionalCloseTestBase):

    def test_person_close_is_unconditional_as_before(self):
        server.tracker_update_task("t1", status="closed")
        self.assertEqual({"status": "closed"}, self._payload())

    def test_person_may_ask_for_a_condition(self):
        server.tracker_update_task("t1", status="closed", expected_revision=0)
        self.assertEqual({"status": "closed", "expected_revision": 0}, self._payload())


if __name__ == "__main__":
    unittest.main()
