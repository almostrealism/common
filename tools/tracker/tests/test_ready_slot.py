"""Tests for the one-ready-task-per-workstream rule.

Close-out closes every open, ready task linked to a workstream when its pull
request merges, so a workstream may hold at most one such task (its "ready
slot"). Every write that could fill an occupied slot is refused by the store,
the REST API reports the refusal as a 409 naming the slot's holder, and a
partial unique index backs the check for writes that bypass it. The v7
migration refuses to add the index over data that already breaks the rule.
"""

import os
import sqlite3
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient

import migrate
from api import create_http_app
from store import ReadySlotTaken, TrackerStore


class _ReadySlotTestBase(unittest.TestCase):
    """A fresh store with one project, one release and a task holding the
    ready slot of workstream ``ws-1``."""

    def setUp(self):
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        tmp.close()
        self.path = tmp.name
        self.store = TrackerStore(self.path)
        self.project = self.store.create_project("Framework", "W1")
        self.release = self.store.create_release("Framework 1.2", self.project["id"])
        self.client = TestClient(create_http_app(self.store))
        self.holder = self._task("stage A", workstream_id="ws-1")

    def tearDown(self):
        self.store.close()
        os.unlink(self.path)

    def _task(self, title, stage="ready", **kwargs):
        return self.store.create_task(
            title=title, stage=stage, project_id=self.project["id"],
            release_id=self.release["id"], **kwargs)

    def _ready_linked(self, workstream_id="ws-1"):
        return [t["id"] for t in self.store.list_tasks(
            workstream_id=workstream_id, status="open", stage="ready")["tasks"]]

    def _assert_refusal_names_holder(self, message):
        self.assertIn("ws-1", message)
        self.assertIn(self.holder["id"], message)
        self.assertIn("backlog", message)
        self.assertIn("blocked_by", message)


class RefusedOperationTests(_ReadySlotTestBase):
    """Each write that would fill an occupied ready slot is refused and
    changes nothing."""

    def test_creating_a_second_ready_linked_task_is_refused(self):
        with self.assertRaises(ReadySlotTaken) as ctx:
            self._task("stage B", workstream_id="ws-1")
        self.assertEqual(("ws-1", self.holder["id"]),
                         (ctx.exception.workstream_id, ctx.exception.holder_id))
        self._assert_refusal_names_holder(str(ctx.exception))
        self.assertEqual(1, self.store.counts()["tasks"])

    def test_a_falsy_non_empty_workstream_id_is_checked_like_any_other(self):
        first = self._task("stage A elsewhere", workstream_id=0)
        with self.assertRaises(ReadySlotTaken) as ctx:
            self._task("stage B elsewhere", workstream_id=0)
        self.assertEqual(first["id"], ctx.exception.holder_id)
        self.assertEqual(2, self.store.counts()["tasks"])

    def test_linking_a_ready_task_is_refused(self):
        other = self._task("stage B")
        with self.assertRaises(ReadySlotTaken):
            self.store.update_task(other["id"], workstream_id="ws-1")
        self.assertIsNone(self.store.get_task(other["id"])["workstream_id"])

    def test_moving_a_ready_task_to_another_occupied_workstream_is_refused(self):
        self._task("other branch", workstream_id="ws-2")
        with self.assertRaises(ReadySlotTaken):
            self.store.update_task(self.holder["id"], workstream_id="ws-2")
        self.assertEqual("ws-1", self.store.get_task(self.holder["id"])["workstream_id"])

    def test_moving_a_linked_task_to_ready_is_refused(self):
        later = self._task("stage B", stage="backlog", workstream_id="ws-1")
        with self.assertRaises(ReadySlotTaken):
            self.store.update_task(later["id"], stage="ready")
        self.assertEqual("backlog", self.store.get_task(later["id"])["stage"])

    def test_reopening_a_ready_linked_task_is_refused(self):
        done = self._task("finished", status="closed", workstream_id="ws-1")
        with self.assertRaises(ReadySlotTaken):
            self.store.update_task(done["id"], status="open")
        self.assertEqual("closed", self.store.get_task(done["id"])["status"])

    def test_a_claim_by_a_workstream_holding_the_slot_is_refused(self):
        claimable = self._task("claimable")
        with self.assertRaises(ReadySlotTaken):
            self.store.claim_next(self.release["id"], "ws-1")
        self.assertIsNone(self.store.get_task(claimable["id"])["workstream_id"])
        self.assertEqual(1, self.store.count_claimable(self.release["id"]))

    def test_a_bulk_import_filling_the_slot_is_refused_whole(self):
        result = self.store.bulk_import([], [], [
            {"id": "imp-1", "title": "unrelated"},
            {"id": "imp-2", "title": "stage B", "stage": "ready", "workstream_id": "ws-1"}])
        self.assertIn("tasks[1]", result["error"])
        self.assertIn(self.holder["id"], result["error"])
        self.assertIsNone(self.store.get_task("imp-1"))

    def test_a_bulk_import_cannot_fill_one_slot_twice(self):
        result = self.store.bulk_import([], [], [
            {"id": "imp-1", "title": "a", "stage": "ready", "workstream_id": "ws-9"},
            {"id": "imp-2", "title": "b", "stage": "ready", "workstream_id": "ws-9"}])
        self.assertIn("imp-1", result["error"])
        self.assertIsNone(self.store.get_task("imp-1"))

    def test_the_rest_api_refuses_with_a_conflict_naming_the_holder(self):
        other = self._task("stage B")
        for method, path, body in (
                ("post", "/v1/tasks",
                 {"title": "stage B", "stage": "ready", "workstream_id": "ws-1"}),
                ("put", f"/v1/tasks/{other['id']}", {"workstream_id": "ws-1"})):
            with self.subTest(path=path):
                resp = getattr(self.client, method)(path, json=body)
                self.assertEqual(409, resp.status_code, resp.text)
                payload = resp.json()
                self.assertFalse(payload["ok"])
                self.assertEqual("ws-1", payload["workstream_id"])
                self.assertEqual(self.holder["id"], payload["ready_task_id"])
                self._assert_refusal_names_holder(payload["error"])
        self.assertEqual([self.holder["id"]], self._ready_linked())

    def test_the_claim_endpoint_refuses_with_a_conflict(self):
        self._task("claimable")
        resp = self.client.post("/v1/claim", json={
            "project": "Framework", "release": "Framework 1.2", "workstream_id": "ws-1"})
        self.assertEqual(409, resp.status_code, resp.text)
        self.assertEqual(self.holder["id"], resp.json()["ready_task_id"])


class AllowedPatternTests(_ReadySlotTestBase):
    """The sanctioned ways to stage more work behind a workstream's task."""

    def test_a_second_linked_task_in_backlog_is_allowed(self):
        later = self._task("stage B", stage="backlog", workstream_id="ws-1")
        self.assertEqual("ws-1", later["workstream_id"])
        self.assertEqual([self.holder["id"]], self._ready_linked())

    def test_an_unlinked_ready_task_blocked_by_the_linked_one_is_allowed(self):
        later = self._task("stage B", blocked_by=[self.holder["id"]])
        self.assertEqual(("ready", None, [self.holder["id"]]),
                         (later["stage"], later["workstream_id"], later["blocked_by"]))
        self.assertEqual(0, self.store.count_claimable(self.release["id"]))
        self.store.close_out("ws-1", "merged")
        self.assertEqual(1, self.store.count_claimable(self.release["id"]))

    def test_the_slot_moves_once_the_old_task_leaves_ready(self):
        later = self._task("stage B", stage="backlog", workstream_id="ws-1")
        self.store.update_task(self.holder["id"], stage="backlog")
        moved = self.store.update_task(later["id"], stage="ready")
        self.assertEqual("ready", moved["stage"])
        self.assertEqual([later["id"]], self._ready_linked())

    def test_the_slot_frees_when_its_task_closes(self):
        self.store.update_task(self.holder["id"], status="closed")
        self._task("stage B", workstream_id="ws-1")
        self.assertEqual(1, len(self._ready_linked()))

    def test_editing_the_holder_itself_is_allowed(self):
        updated = self.store.update_task(self.holder["id"], title="stage A, revised",
                                         stage="ready", workstream_id="ws-1")
        self.assertEqual("stage A, revised", updated["title"])

    def test_unlinking_with_an_empty_workstream_id_frees_the_slot(self):
        other = self._task("stage B", workstream_id="ws-2")
        for task in (self.holder, other):
            unlinked = self.store.update_task(task["id"], workstream_id="")
            self.assertIsNone(unlinked["workstream_id"])
        self.assertNotIn("", self.store.workstreams_awaiting_close_out())

    def test_a_bulk_import_with_an_empty_workstream_id_stores_none(self):
        result = self.store.bulk_import([], [], [
            {"id": "imp-1", "title": "a", "stage": "ready", "workstream_id": ""},
            {"id": "imp-2", "title": "b", "stage": "ready", "workstream_id": ""},
            {"id": self.holder["id"], "workstream_id": ""}])
        self.assertNotIn("error", result)
        for task_id in ("imp-1", "imp-2", self.holder["id"]):
            self.assertIsNone(self.store.get_task(task_id)["workstream_id"])
        self.assertNotIn("", self.store.workstreams_awaiting_close_out())

    def test_other_workstreams_each_hold_their_own_slot(self):
        self._task("other branch", workstream_id="ws-2")
        claimed = self._task("claimable")
        self.assertEqual(claimed["id"],
                         self.store.claim_next(self.release["id"], "ws-3")["id"])


class DatabaseConstraintTests(_ReadySlotTestBase):
    """The partial unique index refuses what the application check would."""

    def _insert(self, task_id, status="open", stage="ready", workstream_id="ws-1"):
        conn = sqlite3.connect(self.path)
        try:
            conn.execute(
                "INSERT INTO tasks (id, title, status, stage, workstream_id, "
                "created_at, updated_at) VALUES (?, 't', ?, ?, ?, 'x', 'x')",
                (task_id, status, stage, workstream_id))
            conn.commit()
        finally:
            conn.close()

    def test_a_direct_insert_bypassing_the_store_is_refused(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self._insert("direct")
        self.assertIsNone(self.store.get_task("direct"))

    def test_the_index_ignores_backlog_closed_and_unlinked_tasks(self):
        self._insert("backlog", stage="backlog")
        self._insert("closed", status="closed")
        self._insert("unlinked-1", workstream_id=None)
        self._insert("unlinked-2", workstream_id=None)
        self.assertEqual(5, self.store.counts()["tasks"])


class MigrationTests(unittest.TestCase):
    """The v7 migration reports existing violations instead of fixing them."""

    def setUp(self):
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        tmp.close()
        self.path = tmp.name
        self.conn = sqlite3.connect(self.path)
        self.conn.executescript(migrate._SCHEMA_V1 + "INSERT INTO schema_version VALUES (1);")
        for script in (migrate._SCHEMA_V2, migrate._SCHEMA_V3, migrate._SCHEMA_V4,
                       migrate._SCHEMA_V5, migrate._SCHEMA_V6):
            self.conn.executescript(script)
        self.conn.execute("UPDATE schema_version SET version = 6")
        self.conn.commit()

    def tearDown(self):
        self.conn.close()
        os.unlink(self.path)

    def _insert(self, task_id, workstream_id, stage="ready", status="open"):
        self.conn.execute(
            "INSERT INTO tasks (id, title, status, stage, workstream_id, created_at, "
            "updated_at) VALUES (?, 't', ?, ?, ?, 'x', 'x')",
            (task_id, status, stage, workstream_id))
        self.conn.commit()

    def test_existing_violations_fail_the_migration_with_the_list(self):
        self._insert("a2", "ws-1")
        self._insert("a1", "ws-1")
        self._insert("b1", "ws-2")
        self._insert("c1", "ws-3")
        self._insert("c2", "ws-3")
        self._insert("c3", "ws-3", stage="backlog")
        with self.assertRaises(migrate.ReadySlotViolations) as ctx:
            migrate.run_migrations(self.conn)
        self.assertEqual({"ws-1": ["a1", "a2"], "ws-3": ["c1", "c2"]},
                         ctx.exception.violations)
        message = str(ctx.exception)
        for name in ("ws-1", "a1", "a2", "ws-3", "c1", "c2"):
            self.assertIn(name, message)
        self.assertNotIn("ws-2", message)
        self.assertEqual(6, migrate._get_version(self.conn))
        self.assertEqual(("open", "ready"), self.conn.execute(
            "SELECT status, stage FROM tasks WHERE id = 'a2'").fetchone())

    def test_clean_data_migrates_and_gains_the_index(self):
        self._insert("a1", "ws-1")
        self._insert("a2", "ws-1", stage="backlog")
        migrate.run_migrations(self.conn)
        self.assertEqual(10, migrate._get_version(self.conn))
        self.assertEqual({}, migrate.ready_slot_violations(self.conn))
        with self.assertRaises(sqlite3.IntegrityError):
            self._insert("a3", "ws-1")


if __name__ == "__main__":
    unittest.main()
