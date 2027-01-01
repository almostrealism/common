"""Tests for the TrackerStore data access layer."""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from store import TrackerStore


def _make_store():
    tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
    tmp.close()
    return TrackerStore(tmp.name), tmp.name


class TestProjects(unittest.TestCase):

    def setUp(self):
        self.store, self.db_path = _make_store()

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_create_and_get(self):
        p = self.store.create_project("Studio")
        self.assertIsNotNone(p["id"])
        self.assertEqual(p["name"], "Studio")
        fetched = self.store.get_project(p["id"])
        self.assertEqual(fetched["name"], "Studio")

    def test_list_empty(self):
        self.assertEqual(self.store.list_projects(), [])

    def test_list_multiple(self):
        self.store.create_project("Studio")
        self.store.create_project("Flowtree")
        projects = self.store.list_projects()
        self.assertEqual(len(projects), 2)
        names = [p["name"] for p in projects]
        self.assertIn("Studio", names)

    def test_update(self):
        p = self.store.create_project("Old")
        updated = self.store.update_project(p["id"], "New")
        self.assertEqual(updated["name"], "New")

    def test_delete(self):
        p = self.store.create_project("ToDelete")
        result = self.store.delete_project(p["id"])
        self.assertTrue(result)
        self.assertIsNone(self.store.get_project(p["id"]))

    def test_delete_nonexistent_returns_false(self):
        self.assertFalse(self.store.delete_project("no-such-id"))


class TestReleases(unittest.TestCase):

    def setUp(self):
        self.store, self.db_path = _make_store()
        self.project = self.store.create_project("Studio")

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_create_with_project(self):
        r = self.store.create_release("0.38", self.project["id"])
        self.assertEqual(r["name"], "0.38")
        self.assertEqual(r["project_id"], self.project["id"])

    def test_create_without_project(self):
        r = self.store.create_release("Standalone")
        self.assertIsNone(r["project_id"])

    def test_list_filtered_by_project(self):
        self.store.create_release("0.38", self.project["id"])
        self.store.create_release("Other")
        releases = self.store.list_releases(self.project["id"])
        self.assertEqual(len(releases), 1)
        self.assertEqual(releases[0]["name"], "0.38")

    def test_update_name(self):
        r = self.store.create_release("Old", self.project["id"])
        updated = self.store.update_release(r["id"], name="New")
        self.assertEqual(updated["name"], "New")


class TestTasks(unittest.TestCase):

    def setUp(self):
        self.store, self.db_path = _make_store()
        self.project = self.store.create_project("Studio")

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_create_and_get(self):
        t = self.store.create_task("Add OAuth")
        fetched = self.store.get_task(t["id"])
        self.assertEqual(fetched["title"], "Add OAuth")
        self.assertEqual(fetched["status"], "open")
        self.assertEqual(fetched["priority"], 0)

    def test_create_with_all_fields(self):
        release = self.store.create_release("0.38", self.project["id"])
        t = self.store.create_task(
            title="Full task",
            description="Some description",
            status="closed",
            priority=2,
            project_id=self.project["id"],
            release_id=release["id"],
            workstream_id="ws-abc",
        )
        self.assertEqual(t["description"], "Some description")
        self.assertEqual(t["status"], "closed")
        self.assertEqual(t["priority"], 2)
        self.assertEqual(t["project_id"], self.project["id"])
        self.assertEqual(t["workstream_id"], "ws-abc")

    def test_priority_default_is_zero(self):
        t = self.store.create_task("No priority specified")
        self.assertEqual(t["priority"], 0)

    def test_update_priority(self):
        t = self.store.create_task("Task")
        updated = self.store.update_task(t["id"], priority=-2)
        self.assertEqual(updated["priority"], -2)

    def test_priority_check_constraint(self):
        import sqlite3
        with self.assertRaises(sqlite3.IntegrityError):
            self.store.create_task("Bad priority", priority=99)

    def test_list_sorted_by_priority(self):
        self.store.create_task("Lowest", priority=-2)
        self.store.create_task("Highest", priority=2)
        self.store.create_task("Medium", priority=0)
        result = self.store.list_tasks(sort="priority", order="desc")
        titles = [t["title"] for t in result["tasks"]]
        self.assertEqual(titles, ["Highest", "Medium", "Lowest"])

    def test_list_filter_by_status(self):
        self.store.create_task("Open task", status="open")
        self.store.create_task("Closed task", status="closed")
        result = self.store.list_tasks(status="open")
        self.assertEqual(result["total"], 1)
        self.assertEqual(result["tasks"][0]["title"], "Open task")

    def test_list_pagination(self):
        for i in range(5):
            self.store.create_task(f"Task {i}")
        result = self.store.list_tasks(limit=2, offset=0)
        self.assertEqual(len(result["tasks"]), 2)
        self.assertEqual(result["total"], 5)

    def test_update_status(self):
        t = self.store.create_task("Task")
        updated = self.store.update_task(t["id"], status="closed")
        self.assertEqual(updated["status"], "closed")

    def test_update_clear_project(self):
        t = self.store.create_task("Task", project_id=self.project["id"])
        updated = self.store.update_task(t["id"], project_id=None)
        # Passing None clears the optional FK field; UNSET leaves it unchanged.
        self.assertIsNone(updated["project_id"])

    def test_delete(self):
        t = self.store.create_task("To delete")
        self.store.delete_task(t["id"])
        self.assertIsNone(self.store.get_task(t["id"]))

    def test_search(self):
        self.store.create_task("OAuth support", description="Implement OAuth 2.0 flow")
        self.store.create_task("Login fix", description="Fix broken login page")
        result = self.store.search_tasks("OAuth")
        self.assertEqual(result["total"], 1)
        self.assertEqual(result["tasks"][0]["title"], "OAuth support")

    def test_counts(self):
        self.store.create_project("Extra")
        self.store.create_task("T1")
        counts = self.store.counts()
        self.assertEqual(counts["projects"], 2)
        self.assertEqual(counts["tasks"], 1)


class TestFirstClosedAt(unittest.TestCase):
    """A task's first closure is recorded permanently, so an agent can tell a
    task a person reopened from one that was never closed, even after the
    description and every artifact are edited or deleted."""

    def setUp(self):
        self.store, self.db_path = _make_store()

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_a_new_open_task_was_never_closed(self):
        t = self.store.create_task("Task")
        self.assertIsNone(t["first_closed_at"])
        self.assertIsNone(self.store.update_task(t["id"], priority=1)["first_closed_at"])

    def test_closing_records_the_closure_and_reopening_keeps_it(self):
        t = self.store.create_task("Task", description="Closed by backlog triage: x.")
        closed = self.store.update_task(t["id"], status="closed")
        self.assertIsNotNone(closed["first_closed_at"])
        reopened = self.store.update_task(t["id"], status="open", description="edited")
        self.assertEqual("open", reopened["status"])
        self.assertEqual(closed["first_closed_at"], reopened["first_closed_at"])
        listed = self.store.list_tasks(status="open", headlines_only=True)["tasks"][0]
        self.assertEqual(closed["first_closed_at"], listed["first_closed_at"])

    def test_closing_with_a_new_description_keeps_search_consistent(self):
        t = self.store.create_task("Task", description="old words")
        self.store.update_task(t["id"], status="closed", description="Closed note. fresh words")
        self.assertEqual(1, self.store.search_tasks("fresh")["total"])
        self.assertEqual(0, self.store.search_tasks("old")["total"])

    def test_a_second_closure_keeps_the_first_time(self):
        t = self.store.create_task("Task")
        first = self.store.update_task(t["id"], status="closed")["first_closed_at"]
        self.store._conn.execute(
            "UPDATE tasks SET status = 'open', updated_at = '2999-01-01T00:00:00Z' "
            "WHERE id = ?", (t["id"],))
        self.assertEqual(first, self.store.update_task(t["id"], status="closed")["first_closed_at"])

    def test_creating_a_closed_task_records_the_closure(self):
        t = self.store.create_task("Imported", status="closed")
        self.assertEqual(t["updated_at"], t["first_closed_at"])

    def test_close_out_records_the_closure(self):
        t = self.store.create_task("Linked", workstream_id="ws-1", stage="ready")
        self.assertEqual([t["id"]], self.store.close_out("ws-1", "merged"))
        self.assertIsNotNone(self.store.get_task(t["id"])["first_closed_at"])

    def test_the_record_cannot_be_cleared_or_rewritten(self):
        import sqlite3
        t = self.store.create_task("Task")
        self.store.update_task(t["id"], status="closed")
        self.store.update_task(t["id"], status="open")
        for value in (None, "2000-01-01T00:00:00Z"):
            with self.subTest(value=value):
                with self.assertRaises(sqlite3.IntegrityError):
                    self.store._conn.execute(
                        "UPDATE tasks SET first_closed_at = ? WHERE id = ?", (value, t["id"]))
        self.assertIsNotNone(self.store.get_task(t["id"])["first_closed_at"])

    def test_a_direct_write_cannot_seed_a_closure_on_a_task_never_closed(self):
        import sqlite3
        t = self.store.create_task("Task")
        with self.assertRaises(sqlite3.IntegrityError):
            self.store._conn.execute(
                "UPDATE tasks SET first_closed_at = updated_at WHERE id = ?", (t["id"],))
        with self.assertRaises(sqlite3.IntegrityError):
            self.store._conn.execute(
                "UPDATE tasks SET first_closed_at = '2026-03-01T00:00:00Z' WHERE id = ?",
                (t["id"],))
        self.assertIsNone(self.store.get_task(t["id"])["first_closed_at"])

    def test_a_direct_write_cannot_stamp_a_closed_task_with_another_time(self):
        import sqlite3
        t = self.store.create_task("Task")
        self.store._conn.execute(
            "UPDATE tasks SET status = 'closed', updated_at = '2026-04-01T00:00:00Z' "
            "WHERE id = ?", (t["id"],))
        with self.assertRaises(sqlite3.IntegrityError):
            self.store._conn.execute(
                "UPDATE tasks SET first_closed_at = '2000-01-01T00:00:00Z' WHERE id = ?",
                (t["id"],))
        self.assertIsNone(self.store.get_task(t["id"])["first_closed_at"])
        self.store._conn.execute(
            "UPDATE tasks SET first_closed_at = updated_at WHERE id = ?", (t["id"],))
        self.assertEqual("2026-04-01T00:00:00Z",
                         self.store.get_task(t["id"])["first_closed_at"])

    def test_migration_backfills_tasks_closed_before_v8(self):
        import migrate
        import sqlite3
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        tmp.close()
        try:
            conn = sqlite3.connect(tmp.name)
            migrate.run_migrations(conn)
            conn.execute("ALTER TABLE tasks DROP COLUMN revision")
            conn.execute("DROP TRIGGER tasks_first_closed_immutable")
            conn.execute("ALTER TABLE tasks DROP COLUMN first_closed_at")
            conn.execute("UPDATE schema_version SET version = 7")
            for task_id, status in (("t-open", "open"), ("t-closed", "closed")):
                conn.execute(
                    "INSERT INTO tasks (id, title, status, created_at, updated_at) "
                    "VALUES (?, 'Old', ?, '2026-01-01T00:00:00Z', '2026-02-01T00:00:00Z')",
                    (task_id, status))
            conn.commit()
            conn.close()

            store = TrackerStore(tmp.name)
            try:
                self.assertEqual(10, migrate._get_version(store._conn))
                self.assertIsNone(store.get_task("t-open")["first_closed_at"])
                self.assertEqual("2026-02-01T00:00:00Z",
                                 store.get_task("t-closed")["first_closed_at"])
            finally:
                store.close()
        finally:
            os.unlink(tmp.name)


class TestArtifacts(unittest.TestCase):

    def setUp(self):
        self.store, self.db_path = _make_store()
        self.project = self.store.create_project("Studio", workspace_id="W1")
        self.task = self.store.create_task("Task", project_id=self.project["id"])

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_create_and_get(self):
        a = self.store.create_artifact(
            self.task["id"], "comment", "a note", "person")
        self.assertIsNotNone(a["id"])
        self.assertEqual(a["artifact_type"], "comment")
        self.assertEqual(a["content"], "a note")
        self.assertEqual(a["author"], "person")
        self.assertEqual(a["task_id"], self.task["id"])
        fetched = self.store.get_artifact(a["id"])
        self.assertEqual(fetched["content"], "a note")

    def test_artifact_carries_the_tasks_workspace(self):
        a = self.store.create_artifact(
            self.task["id"], "comment", "n", "person")
        self.assertEqual(a["workspace_id"], "W1")

    def test_create_on_unknown_task_returns_none(self):
        self.assertIsNone(
            self.store.create_artifact("no-such-task", "comment", "n", "person"))

    def test_type_check_constraint(self):
        import sqlite3
        with self.assertRaises(sqlite3.IntegrityError):
            self.store.create_artifact(self.task["id"], "sketch", "n", "person")

    def test_list_is_chronological(self):
        self.store.create_artifact(
            self.task["id"], "comment", "first", "person",
            created_at="2026-01-01T00:00:00Z")
        self.store.create_artifact(
            self.task["id"], "reference", "https://example/x", "ws/job",
            created_at="2026-01-02T00:00:00Z")
        artifacts = self.store.list_artifacts(self.task["id"])
        self.assertEqual([a["content"] for a in artifacts],
                         ["first", "https://example/x"])

    def test_list_is_scoped_to_one_task(self):
        other = self.store.create_task("Other", project_id=self.project["id"])
        self.store.create_artifact(self.task["id"], "comment", "mine", "person")
        self.store.create_artifact(other["id"], "comment", "theirs", "person")
        self.assertEqual(
            [a["content"] for a in self.store.list_artifacts(self.task["id"])],
            ["mine"])

    def test_delete(self):
        a = self.store.create_artifact(self.task["id"], "comment", "n", "person")
        self.assertTrue(self.store.delete_artifact(a["id"]))
        self.assertIsNone(self.store.get_artifact(a["id"]))

    def test_delete_nonexistent_returns_false(self):
        self.assertFalse(self.store.delete_artifact("no-such-id"))

    def test_deleting_the_task_removes_its_artifacts(self):
        a = self.store.create_artifact(self.task["id"], "memory", "mem-1", "person")
        self.store.delete_task(self.task["id"])
        self.assertIsNone(self.store.get_artifact(a["id"]))


class TestBulkImport(unittest.TestCase):

    def setUp(self):
        self.store, self.db_path = _make_store()

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_import_and_idempotency(self):
        import uuid
        project_id = str(uuid.uuid4())
        task_id = str(uuid.uuid4())
        payload = {
            "projects": [{"id": project_id, "name": "Imported", "workspace_id": "W1"}],
            "releases": [],
            "tasks": [{"id": task_id, "title": "T1", "project_id": project_id}],
        }
        result1 = self.store.bulk_import(**payload)
        self.assertEqual(result1["created"]["projects"], 1)
        self.assertEqual(result1["created"]["tasks"], 1)

        result2 = self.store.bulk_import(**payload)
        self.assertEqual(result2["created"]["projects"], 0)
        self.assertEqual(result2["updated"]["projects"], 1)

    def test_import_carries_priority(self):
        import uuid
        task_id = str(uuid.uuid4())
        result = self.store.bulk_import(
            projects=[],
            releases=[],
            tasks=[{"id": task_id, "title": "Important", "priority": 2}],
        )
        self.assertEqual(result["created"]["tasks"], 1)
        self.assertEqual(self.store.get_task(task_id)["priority"], 2)

    def test_import_rejects_priority_out_of_range(self):
        import uuid
        result = self.store.bulk_import(
            projects=[],
            releases=[],
            tasks=[{"id": str(uuid.uuid4()), "title": "Bad", "priority": 5}],
        )
        self.assertIn("error", result)

    def test_a_reopened_task_keeps_its_first_closure_through_export_and_import(self):
        t = self.store.create_task("Task")
        self.store.update_task(t["id"], status="closed")
        exported = self.store.update_task(t["id"], status="open")
        self.assertIsNotNone(exported["first_closed_at"])

        target, target_path = _make_store()
        try:
            result = target.bulk_import(projects=[], releases=[], tasks=[exported])
            self.assertEqual(1, result["created"]["tasks"])
            imported = target.get_task(t["id"])
            self.assertEqual("open", imported["status"])
            self.assertEqual(exported["first_closed_at"], imported["first_closed_at"])
        finally:
            target.close()
            os.unlink(target_path)

    def test_import_never_adds_a_closure_record_to_an_existing_task(self):
        t = self.store.create_task("Task")
        result = self.store.bulk_import(projects=[], releases=[], tasks=[
            {"id": t["id"], "first_closed_at": "2026-03-01T00:00:00Z"}])
        self.assertEqual(1, result["updated"]["tasks"])
        task = self.store.get_task(t["id"])
        self.assertEqual("open", task["status"])
        self.assertIsNone(task["first_closed_at"])

    def test_import_closing_an_existing_task_stamps_it_now_not_with_the_supplied_time(self):
        t = self.store.create_task("Task")
        self.store.bulk_import(projects=[], releases=[], tasks=[
            {"id": t["id"], "status": "closed", "first_closed_at": "2000-01-01T00:00:00Z"}])
        task = self.store.get_task(t["id"])
        self.assertEqual("closed", task["status"])
        self.assertEqual(task["updated_at"], task["first_closed_at"])
        self.assertNotEqual("2000-01-01T00:00:00Z", task["first_closed_at"])

    def test_import_never_replaces_or_clears_a_stored_closure_record(self):
        t = self.store.create_task("Task")
        first = self.store.update_task(t["id"], status="closed")["first_closed_at"]
        self.store.update_task(t["id"], status="open")
        for value in ("2000-01-01T00:00:00Z", None, ""):
            with self.subTest(value=value):
                result = self.store.bulk_import(projects=[], releases=[], tasks=[
                    {"id": t["id"], "first_closed_at": value}])
                self.assertEqual(1, result["updated"]["tasks"])
                self.assertEqual(first, self.store.get_task(t["id"])["first_closed_at"])

    def test_an_imported_task_without_the_field_was_never_closed(self):
        import uuid
        task_id = str(uuid.uuid4())
        self.store.bulk_import(projects=[], releases=[], tasks=[{"id": task_id, "title": "T"}])
        self.assertIsNone(self.store.get_task(task_id)["first_closed_at"])

    def test_an_imported_closed_task_without_the_field_is_stamped(self):
        import uuid
        task_id = str(uuid.uuid4())
        self.store.bulk_import(projects=[], releases=[], tasks=[
            {"id": task_id, "title": "T", "status": "closed",
             "updated_at": "2026-04-01T00:00:00Z"}])
        self.assertEqual("2026-04-01T00:00:00Z", self.store.get_task(task_id)["first_closed_at"])

    def test_import_rejects_a_non_string_first_closure(self):
        import uuid
        task_id = str(uuid.uuid4())
        result = self.store.bulk_import(projects=[], releases=[], tasks=[
            {"id": task_id, "title": "T", "first_closed_at": 12345}])
        self.assertIn("first_closed_at", result["error"])
        self.assertIsNone(self.store.get_task(task_id))

    def test_import_rejects_a_falsy_first_closure_that_is_not_absent(self):
        import uuid
        for value in (0, False, [], {}):
            with self.subTest(value=value):
                task_id = str(uuid.uuid4())
                result = self.store.bulk_import(projects=[], releases=[], tasks=[
                    {"id": task_id, "title": "T", "first_closed_at": value}])
                self.assertIn("first_closed_at", result["error"])
                self.assertIsNone(self.store.get_task(task_id))

    def test_import_rejects_a_first_closure_that_is_not_a_timestamp(self):
        import uuid
        for value in ("closed", "2026-13-01T00:00:00Z", "2026-03-01", "T"):
            with self.subTest(value=value):
                task_id = str(uuid.uuid4())
                result = self.store.bulk_import(projects=[], releases=[], tasks=[
                    {"id": task_id, "title": "T", "first_closed_at": value}])
                self.assertIn("first_closed_at", result["error"])
                self.assertIsNone(self.store.get_task(task_id))

    def test_import_accepts_an_offset_timestamp_for_a_new_task(self):
        import uuid
        task_id = str(uuid.uuid4())
        result = self.store.bulk_import(projects=[], releases=[], tasks=[
            {"id": task_id, "title": "T", "first_closed_at": "2026-03-01T00:00:00+00:00"}])
        self.assertEqual(1, result["created"]["tasks"])
        self.assertEqual("2026-03-01T00:00:00+00:00",
                         self.store.get_task(task_id)["first_closed_at"])


if __name__ == "__main__":
    unittest.main()
