"""Tests for conditional task updates and the reopen guard of close-out.

An automated writer reads a task, decides, and writes. A person who reopens or
edits the task in between must win: the writer passes the ``status`` and
``revision`` it read, and the store applies the update only while the row still
has them, checking that inside the UPDATE statement itself. Merge close-out is
given the merge time, so a task it closed and a person reopened after that merge
is not closed again by the same merge.
"""

import os
import sys
import tempfile
import unittest
from datetime import datetime, timedelta

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient

from api import create_http_app
from store import PreconditionFailed, TrackerStore


class _InterleavingConnection:
    """A connection that runs *before_update* once, just before the first
    ``UPDATE tasks`` statement it is asked to execute, and otherwise passes
    every call to the wrapped connection."""

    def __init__(self, conn, before_update):
        self._conn = conn
        self._before_update = before_update

    def execute(self, sql, *args):
        """Execute *sql*, first running the interleaved write when it is the
        first task update."""
        if self._before_update and sql.lstrip().startswith("UPDATE tasks SET"):
            action, self._before_update = self._before_update, None
            action()
        return self._conn.execute(sql, *args)

    def __getattr__(self, name):
        return getattr(self._conn, name)


class _StoreTestBase(unittest.TestCase):
    """A fresh store with one project, one release, and an HTTP client."""

    def setUp(self):
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        tmp.close()
        self.path = tmp.name
        self.store = TrackerStore(self.path)
        self.project = self.store.create_project("Framework", "W1")
        self.release = self.store.create_release("Framework 1.2", self.project["id"])
        self.client = TestClient(create_http_app(self.store))

    def tearDown(self):
        self.store.close()
        os.unlink(self.path)

    def _task(self, title="Fix it", **kwargs):
        return self.store.create_task(title=title, project_id=self.project["id"],
                                      release_id=self.release["id"], **kwargs)


class ConditionalUpdateTests(_StoreTestBase):

    def test_reopen_between_read_and_automated_close_survives(self):
        task = self._task(description="original")
        seen = self.store.get_task(task["id"])
        self.store.update_task(task["id"], status="closed")
        self.store.update_task(task["id"], status="open")
        with self.assertRaises(PreconditionFailed) as refusal:
            self.store.update_task(task["id"], status="closed", description="Closed by triage",
                                   expected_status=seen["status"],
                                   expected_revision=seen["revision"])
        now = self.store.get_task(task["id"])
        self.assertEqual("open", now["status"])
        self.assertEqual("original", now["description"])
        self.assertEqual(seen["revision"] + 2, now["revision"])
        self.assertEqual(now, refusal.exception.task)

    def test_reopen_landing_inside_the_close_is_still_refused(self):
        """The reopen is written through another connection after the close's
        own read of the task and immediately before its UPDATE, so only a
        condition inside the UPDATE statement can see it."""
        task = self._task()
        seen = self.store.get_task(task["id"])
        self.store.update_task(task["id"], status="closed")
        self.store.update_task(task["id"], status="open")
        person = TrackerStore(self.path)
        try:
            closer = TrackerStore(self.path)
            try:
                reread = closer.get_task(task["id"])

                def reopen():
                    person.update_task(task["id"], status="closed")
                    person.update_task(task["id"], status="open", description="reopened")

                closer._conn = _InterleavingConnection(closer._conn, reopen)
                with self.assertRaises(PreconditionFailed):
                    closer.update_task(task["id"], status="closed",
                                       expected_status=reread["status"],
                                       expected_revision=reread["revision"])
            finally:
                closer.close()
        finally:
            person.close()
        now = self.store.get_task(task["id"])
        self.assertEqual("open", now["status"])
        self.assertEqual("reopened", now["description"])
        self.assertGreater(now["revision"], seen["revision"])

    def test_close_applies_when_the_task_is_as_it_was_read(self):
        task = self._task()
        seen = self.store.get_task(task["id"])
        closed = self.store.update_task(task["id"], status="closed",
                                        expected_status="open",
                                        expected_revision=seen["revision"])
        self.assertEqual("closed", closed["status"])
        self.assertEqual(seen["revision"] + 1, closed["revision"])

    def test_expected_status_alone_is_a_condition(self):
        task = self._task()
        self.store.update_task(task["id"], status="closed")
        with self.assertRaises(PreconditionFailed):
            self.store.update_task(task["id"], description="note", expected_status="open")
        self.assertIsNone(self.store.get_task(task["id"])["description"])

    def test_unconditional_update_works_as_before(self):
        task = self._task()
        self.assertEqual(0, task["revision"])
        self.store.update_task(task["id"], status="closed")
        reopened = self.store.update_task(task["id"], status="open")
        self.assertEqual("open", reopened["status"])
        self.assertEqual(2, reopened["revision"])
        self.assertIsNone(self.store.update_task("missing", status="closed",
                                                 expected_revision=0))

    def test_every_task_write_moves_the_revision(self):
        task = self._task(stage="ready")
        claimed = self.store.claim_next(self.release["id"], "ws-1")
        self.assertEqual(task["revision"] + 1, claimed["revision"])
        self.store.close_out("ws-1", "merged")
        closed = self.store.get_task(task["id"])
        self.assertEqual(claimed["revision"] + 1, closed["revision"])
        self.store.bulk_import([], [], [{"id": task["id"], "title": "Renamed"}])
        self.assertEqual(closed["revision"] + 1, self.store.get_task(task["id"])["revision"])


class CloseOutReopenTests(_StoreTestBase):

    _BEFORE_REOPEN = "2026-01-01T00:00:00Z"
    _AFTER_REOPEN = "2999-01-01T00:00:00Z"

    def _claimed(self):
        task = self._task(stage="ready", workstream_id="ws-1")
        return task["id"]

    def test_merge_does_not_close_a_task_reopened_after_it(self):
        task_id = self._claimed()
        self.assertEqual([task_id], self.store.close_out("ws-1", "merged", self._BEFORE_REOPEN))
        self.store.update_task(task_id, status="open")
        self.assertEqual([], self.store.close_out("ws-1", "merged", self._BEFORE_REOPEN))
        self.assertEqual("open", self.store.get_task(task_id)["status"])

    def test_a_later_merge_closes_the_reopened_task(self):
        task_id = self._claimed()
        self.store.close_out("ws-1", "merged", self._BEFORE_REOPEN)
        self.store.update_task(task_id, status="open")
        self.assertEqual([task_id], self.store.close_out("ws-1", "merged", self._AFTER_REOPEN))
        self.assertEqual("closed", self.store.get_task(task_id)["status"])

    def test_reopen_in_the_merge_second_is_left_open(self):
        task_id = self._claimed()
        self.store.close_out("ws-1", "merged")
        reopened = self.store.update_task(task_id, status="open")
        self.assertEqual([], self.store.close_out("ws-1", "merged", reopened["updated_at"]))
        self.assertEqual("open", self.store.get_task(task_id)["status"])

    def test_reopen_one_second_before_the_merge_is_closed(self):
        task_id = self._claimed()
        self.store.close_out("ws-1", "merged")
        reopened = self.store.update_task(task_id, status="open")
        merged_at = (datetime.strptime(reopened["updated_at"], "%Y-%m-%dT%H:%M:%SZ")
                     + timedelta(seconds=1)).strftime("%Y-%m-%dT%H:%M:%SZ")
        self.assertEqual([task_id], self.store.close_out("ws-1", "merged", merged_at))
        self.assertEqual("closed", self.store.get_task(task_id)["status"])

    def test_merge_closes_a_task_never_closed_whatever_its_merge_time(self):
        task_id = self._claimed()
        self.assertEqual([task_id], self.store.close_out("ws-1", "merged", self._BEFORE_REOPEN))

    def test_merge_time_in_another_zone_is_compared_as_utc(self):
        task_id = self._claimed()
        self.store.close_out("ws-1", "merged")
        self.store.update_task(task_id, status="open")
        self.assertEqual([], self.store.close_out("ws-1", "merged", "2026-01-01T02:00:00+02:00"))

    def test_without_a_merge_time_close_out_works_as_before(self):
        task_id = self._claimed()
        self.store.close_out("ws-1", "merged")
        self.store.update_task(task_id, status="open")
        self.assertEqual([task_id], self.store.close_out("ws-1", "merged"))


class ConditionalUpdateApiTests(_StoreTestBase):

    def test_stale_revision_is_a_409_carrying_the_current_task(self):
        task = self._task()
        self.store.update_task(task["id"], status="closed")
        self.store.update_task(task["id"], status="open")
        resp = self.client.put(f"/v1/tasks/{task['id']}", json={
            "status": "closed", "expected_status": "open", "expected_revision": 0})
        self.assertEqual(409, resp.status_code, resp.text)
        body = resp.json()
        self.assertTrue(body["precondition_failed"])
        self.assertEqual("open", body["task"]["status"])
        self.assertEqual(2, body["task"]["revision"])
        self.assertEqual("open", self.store.get_task(task["id"])["status"])

    def test_current_revision_is_applied(self):
        task = self._task()
        resp = self.client.put(f"/v1/tasks/{task['id']}", json={
            "status": "closed", "expected_status": "open", "expected_revision": 0})
        self.assertEqual(200, resp.status_code, resp.text)
        self.assertEqual("closed", resp.json()["task"]["status"])

    def test_malformed_preconditions_are_refused(self):
        task = self._task()
        for body in ({"expected_revision": "0"}, {"expected_revision": True},
                     {"expected_revision": -1}, {"expected_status": "gone"}):
            resp = self.client.put(f"/v1/tasks/{task['id']}", json={"status": "closed", **body})
            self.assertEqual(400, resp.status_code, body)
        self.assertEqual("open", self.store.get_task(task["id"])["status"])

    def test_close_out_takes_a_merge_time(self):
        task_id = self._task(stage="ready", workstream_id="ws-1")["id"]
        self.store.close_out("ws-1", "merged")
        self.store.update_task(task_id, status="open")
        resp = self.client.post("/v1/close-out", json={
            "workstream_id": "ws-1", "outcome": "merged", "merged_at": "2026-01-01T00:00:00Z"})
        self.assertEqual(200, resp.status_code, resp.text)
        self.assertEqual([], resp.json()["task_ids"])
        bad = self.client.post("/v1/close-out", json={
            "workstream_id": "ws-1", "outcome": "merged", "merged_at": "yesterday"})
        self.assertEqual(400, bad.status_code, bad.text)
        self.assertEqual("open", self.store.get_task(task_id)["status"])


if __name__ == "__main__":
    unittest.main()
