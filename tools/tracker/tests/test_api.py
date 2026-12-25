"""Tests for the ar-tracker HTTP API handlers."""

import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient

from store import TrackerStore
from api import create_http_app


def _make_client(auth_token=None):
    """Create a TestClient backed by a temporary on-disk SQLite database."""
    tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
    tmp.close()
    store = TrackerStore(tmp.name)
    app = create_http_app(store, auth_token=auth_token)
    return TestClient(app), store, tmp.name


class TestHealth(unittest.TestCase):

    def test_health_returns_ok(self):
        client, store, path = _make_client()
        resp = client.get("/api/health")
        self.assertEqual(resp.status_code, 200)
        body = resp.json()
        self.assertTrue(body["ok"])
        self.assertIn("counts", body)
        store.close()
        os.unlink(path)


class TestAuth(unittest.TestCase):

    def test_no_auth_required_when_token_not_set(self):
        client, store, path = _make_client(auth_token=None)
        resp = client.get("/v1/projects")
        self.assertEqual(resp.status_code, 200)
        store.close()
        os.unlink(path)

    def test_auth_required_when_token_set(self):
        client, store, path = _make_client(auth_token="secret")
        resp = client.get("/v1/projects")
        self.assertEqual(resp.status_code, 401)
        store.close()
        os.unlink(path)

    def test_valid_token_grants_access(self):
        client, store, path = _make_client(auth_token="secret")
        resp = client.get("/v1/projects", headers={"Authorization": "Bearer secret"})
        self.assertEqual(resp.status_code, 200)
        store.close()
        os.unlink(path)

    def test_wrong_token_rejected(self):
        client, store, path = _make_client(auth_token="secret")
        resp = client.get("/v1/projects", headers={"Authorization": "Bearer wrong"})
        self.assertEqual(resp.status_code, 401)
        store.close()
        os.unlink(path)


class TestProjects(unittest.TestCase):

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_list_empty(self):
        resp = self.client.get("/v1/projects")
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.json()["projects"], [])

    def test_create_and_get(self):
        resp = self.client.post("/v1/projects", json={"name": "Studio", "workspace_id": "W1"})
        self.assertEqual(resp.status_code, 201)
        body = resp.json()
        self.assertTrue(body["ok"])
        project_id = body["project"]["id"]

        resp2 = self.client.get(f"/v1/projects/{project_id}")
        self.assertEqual(resp2.status_code, 200)
        self.assertEqual(resp2.json()["project"]["name"], "Studio")

    def test_create_requires_name(self):
        resp = self.client.post("/v1/projects", json={})
        self.assertEqual(resp.status_code, 400)

    def test_update_project(self):
        create_resp = self.client.post("/v1/projects", json={"name": "Old", "workspace_id": "W1"})
        project_id = create_resp.json()["project"]["id"]

        resp = self.client.put(f"/v1/projects/{project_id}", json={"name": "New"})
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.json()["project"]["name"], "New")

    def test_delete_project(self):
        create_resp = self.client.post("/v1/projects", json={"name": "ToDelete", "workspace_id": "W1"})
        project_id = create_resp.json()["project"]["id"]

        resp = self.client.delete(f"/v1/projects/{project_id}")
        self.assertEqual(resp.status_code, 200)
        self.assertTrue(resp.json()["ok"])

        resp2 = self.client.get(f"/v1/projects/{project_id}")
        self.assertEqual(resp2.status_code, 404)

    def test_get_nonexistent_returns_404(self):
        resp = self.client.get("/v1/projects/does-not-exist")
        self.assertEqual(resp.status_code, 404)


class TestReleases(unittest.TestCase):

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()
        proj_resp = self.client.post("/v1/projects", json={"name": "Studio", "workspace_id": "W1"})
        self.project_id = proj_resp.json()["project"]["id"]

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_create_release_with_project(self):
        resp = self.client.post(
            "/v1/releases",
            json={"name": "0.38", "project_id": self.project_id},
        )
        self.assertEqual(resp.status_code, 201)
        self.assertEqual(resp.json()["release"]["project_id"], self.project_id)

    def test_list_releases_filtered(self):
        self.client.post(
            "/v1/releases",
            json={"name": "0.38", "project_id": self.project_id},
        )
        self.client.post("/v1/releases", json={"name": "Other"})

        resp = self.client.get(f"/v1/releases?project_id={self.project_id}")
        releases = resp.json()["releases"]
        self.assertEqual(len(releases), 1)
        self.assertEqual(releases[0]["name"], "0.38")

    def test_delete_release_nullifies_tasks(self):
        rel_resp = self.client.post(
            "/v1/releases", json={"name": "0.38", "project_id": self.project_id}
        )
        release_id = rel_resp.json()["release"]["id"]
        task_resp = self.client.post(
            "/v1/tasks",
            json={"title": "Fix bug", "release_id": release_id},
        )
        task_id = task_resp.json()["task"]["id"]

        self.client.delete(f"/v1/releases/{release_id}")

        task = self.client.get(f"/v1/tasks/{task_id}").json()["task"]
        self.assertIsNone(task["release_id"])


class TestTasks(unittest.TestCase):

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()
        proj_resp = self.client.post("/v1/projects", json={"name": "Studio", "workspace_id": "W1"})
        self.project_id = proj_resp.json()["project"]["id"]

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_create_and_get_task(self):
        resp = self.client.post(
            "/v1/tasks",
            json={"title": "Add OAuth", "project_id": self.project_id},
        )
        self.assertEqual(resp.status_code, 201)
        task_id = resp.json()["task"]["id"]

        resp2 = self.client.get(f"/v1/tasks/{task_id}")
        self.assertEqual(resp2.status_code, 200)
        self.assertEqual(resp2.json()["task"]["title"], "Add OAuth")
        self.assertEqual(resp2.json()["task"]["status"], "open")
        self.assertEqual(resp2.json()["task"]["priority"], 0)

    def test_create_requires_title(self):
        resp = self.client.post("/v1/tasks", json={})
        self.assertEqual(resp.status_code, 400)

    def test_invalid_status_rejected(self):
        resp = self.client.post(
            "/v1/tasks", json={"title": "t", "status": "invalid"}
        )
        self.assertEqual(resp.status_code, 400)

    def test_create_with_priority(self):
        resp = self.client.post(
            "/v1/tasks", json={"title": "Important", "priority": 2}
        )
        self.assertEqual(resp.status_code, 201)
        self.assertEqual(resp.json()["task"]["priority"], 2)

    def test_create_priority_out_of_range_rejected(self):
        resp = self.client.post(
            "/v1/tasks", json={"title": "Bad", "priority": 99}
        )
        self.assertEqual(resp.status_code, 400)

    def test_create_priority_non_integer_rejected(self):
        resp = self.client.post(
            "/v1/tasks", json={"title": "Bad", "priority": "high"}
        )
        self.assertEqual(resp.status_code, 400)

    def test_update_priority(self):
        create_resp = self.client.post("/v1/tasks", json={"title": "T"})
        task_id = create_resp.json()["task"]["id"]
        resp = self.client.put(f"/v1/tasks/{task_id}", json={"priority": -2})
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.json()["task"]["priority"], -2)

    def test_update_priority_out_of_range_rejected(self):
        create_resp = self.client.post("/v1/tasks", json={"title": "T"})
        task_id = create_resp.json()["task"]["id"]
        resp = self.client.put(f"/v1/tasks/{task_id}", json={"priority": 5})
        self.assertEqual(resp.status_code, 400)

    def test_list_sort_by_priority(self):
        self.client.post("/v1/tasks", json={"title": "Lo", "priority": -2})
        self.client.post("/v1/tasks", json={"title": "Hi", "priority": 2})
        resp = self.client.get("/v1/tasks?sort=priority&order=desc")
        titles = [t["title"] for t in resp.json()["tasks"]]
        self.assertEqual(titles[0], "Hi")
        self.assertEqual(titles[-1], "Lo")

    def test_list_tasks_filtered_by_status(self):
        self.client.post("/v1/tasks", json={"title": "Open task", "status": "open"})
        self.client.post("/v1/tasks", json={"title": "Closed task", "status": "closed"})

        resp = self.client.get("/v1/tasks?status=open")
        tasks = resp.json()["tasks"]
        self.assertEqual(len(tasks), 1)
        self.assertEqual(tasks[0]["title"], "Open task")

    def test_list_pagination(self):
        for i in range(5):
            self.client.post("/v1/tasks", json={"title": f"Task {i}"})

        resp = self.client.get("/v1/tasks?limit=2&offset=0")
        body = resp.json()
        self.assertEqual(len(body["tasks"]), 2)
        self.assertEqual(body["total"], 5)

    def test_update_task_title(self):
        create_resp = self.client.post("/v1/tasks", json={"title": "Old title"})
        task_id = create_resp.json()["task"]["id"]

        resp = self.client.put(f"/v1/tasks/{task_id}", json={"title": "New title"})
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.json()["task"]["title"], "New title")

    def test_update_task_close(self):
        create_resp = self.client.post("/v1/tasks", json={"title": "Task"})
        task_id = create_resp.json()["task"]["id"]

        resp = self.client.put(f"/v1/tasks/{task_id}", json={"status": "closed"})
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.json()["task"]["status"], "closed")

    def test_a_reopened_task_keeps_its_first_closure_through_the_api(self):
        """No PUT can clear the closure record: an agent deciding whether a
        person reopened a task reads it even after the description is gone."""
        task_id = self.client.post("/v1/tasks", json={"title": "Task"}).json()["task"]["id"]
        closed = self.client.put(f"/v1/tasks/{task_id}", json={
            "status": "closed", "description": "Closed by backlog triage: 2026-12-16."})
        first_closed_at = closed.json()["task"]["first_closed_at"]
        self.assertIsNotNone(first_closed_at)
        self.client.put(f"/v1/tasks/{task_id}", json={
            "status": "open", "description": "", "first_closed_at": None})
        task = self.client.get(f"/v1/tasks/{task_id}").json()["task"]
        self.assertEqual("open", task["status"])
        self.assertEqual(first_closed_at, task["first_closed_at"])

    def test_update_task_clear_release(self):
        rel_resp = self.client.post("/v1/releases", json={"name": "0.38"})
        release_id = rel_resp.json()["release"]["id"]
        create_resp = self.client.post(
            "/v1/tasks", json={"title": "Task", "release_id": release_id}
        )
        task_id = create_resp.json()["task"]["id"]

        resp = self.client.put(f"/v1/tasks/{task_id}", json={"release_id": None})
        self.assertEqual(resp.status_code, 200)
        self.assertIsNone(resp.json()["task"]["release_id"])

    def test_delete_task(self):
        create_resp = self.client.post("/v1/tasks", json={"title": "To delete"})
        task_id = create_resp.json()["task"]["id"]

        self.client.delete(f"/v1/tasks/{task_id}")
        resp = self.client.get(f"/v1/tasks/{task_id}")
        self.assertEqual(resp.status_code, 404)

    def test_project_tasks_sub_resource(self):
        self.client.post(
            "/v1/tasks",
            json={"title": "In project", "project_id": self.project_id},
        )
        self.client.post("/v1/tasks", json={"title": "No project"})

        resp = self.client.get(f"/v1/projects/{self.project_id}/tasks")
        tasks = resp.json()["tasks"]
        self.assertEqual(len(tasks), 1)
        self.assertEqual(tasks[0]["title"], "In project")


class TestSearch(unittest.TestCase):

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()
        self.client.post(
            "/v1/tasks",
            json={"title": "Add OAuth support", "description": "Implement OAuth 2.0"},
        )
        self.client.post(
            "/v1/tasks",
            json={"title": "Fix login bug", "description": "The login page crashes"},
        )

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_search_by_title(self):
        resp = self.client.get("/v1/search/tasks?q=OAuth")
        self.assertEqual(resp.status_code, 200)
        tasks = resp.json()["tasks"]
        self.assertEqual(len(tasks), 1)
        self.assertEqual(tasks[0]["title"], "Add OAuth support")

    def test_search_requires_q(self):
        resp = self.client.get("/v1/search/tasks")
        self.assertEqual(resp.status_code, 400)


class TestHeadlines(unittest.TestCase):
    """Tests for the fields=headlines projection on list and search."""

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()
        self.client.post(
            "/v1/tasks",
            json={"title": "First task", "description": "Long description here"},
        )
        self.client.post(
            "/v1/tasks",
            json={"title": "Second task", "description": "Another long description"},
        )

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_list_full_includes_description(self):
        resp = self.client.get("/v1/tasks?fields=full")
        self.assertEqual(resp.status_code, 200)
        task = resp.json()["tasks"][0]
        self.assertIn("description", task)

    def test_list_headlines_omits_description(self):
        resp = self.client.get("/v1/tasks?fields=headlines")
        self.assertEqual(resp.status_code, 200)
        tasks = resp.json()["tasks"]
        self.assertEqual(len(tasks), 2)
        for task in tasks:
            self.assertNotIn("description", task)
            self.assertIn("id", task)
            self.assertIn("title", task)
            self.assertIn("priority", task)
            self.assertIn("status", task)
            self.assertIn("created_at", task)

    def test_list_default_is_full(self):
        resp = self.client.get("/v1/tasks")
        task = resp.json()["tasks"][0]
        self.assertIn("description", task)

    def test_list_invalid_fields_rejected(self):
        resp = self.client.get("/v1/tasks?fields=invalid")
        self.assertEqual(resp.status_code, 400)

    def test_search_headlines_omits_description(self):
        resp = self.client.get("/v1/search/tasks?q=task&fields=headlines")
        self.assertEqual(resp.status_code, 200)
        tasks = resp.json()["tasks"]
        self.assertGreater(len(tasks), 0)
        for task in tasks:
            self.assertNotIn("description", task)
            self.assertIn("title", task)

    def test_search_full_includes_description(self):
        resp = self.client.get("/v1/search/tasks?q=task&fields=full")
        self.assertEqual(resp.status_code, 200)
        tasks = resp.json()["tasks"]
        self.assertGreater(len(tasks), 0)
        for task in tasks:
            self.assertIn("description", task)

    def test_search_invalid_fields_rejected(self):
        resp = self.client.get("/v1/search/tasks?q=task&fields=invalid")
        self.assertEqual(resp.status_code, 400)


class TestProjectSummary(unittest.TestCase):
    """Tests for GET /v1/projects/{id}/summary."""

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()
        proj_resp = self.client.post("/v1/projects", json={"name": "Studio", "workspace_id": "W1"})
        self.project_id = proj_resp.json()["project"]["id"]
        rel_resp = self.client.post(
            "/v1/releases", json={"name": "0.38", "project_id": self.project_id}
        )
        self.release_id = rel_resp.json()["release"]["id"]

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_summary_empty_project(self):
        resp = self.client.get(f"/v1/projects/{self.project_id}/summary")
        self.assertEqual(resp.status_code, 200)
        body = resp.json()
        self.assertTrue(body["ok"])
        s = body["summary"]
        self.assertEqual(s["total_tasks"], 0)
        self.assertEqual(s["by_status"], {})
        self.assertEqual(s["by_priority"], {})

    def test_summary_counts_tasks(self):
        self.client.post(
            "/v1/tasks",
            json={"title": "Open", "project_id": self.project_id, "priority": 1},
        )
        self.client.post(
            "/v1/tasks",
            json={
                "title": "Closed",
                "project_id": self.project_id,
                "status": "closed",
                "release_id": self.release_id,
            },
        )
        resp = self.client.get(f"/v1/projects/{self.project_id}/summary")
        s = resp.json()["summary"]
        self.assertEqual(s["total_tasks"], 2)
        self.assertEqual(s["by_status"]["open"], 1)
        self.assertEqual(s["by_status"]["closed"], 1)
        self.assertEqual(s["by_priority"]["1"], 1)
        self.assertEqual(s["by_priority"]["0"], 1)

    def test_summary_by_release(self):
        self.client.post(
            "/v1/tasks",
            json={
                "title": "In release",
                "project_id": self.project_id,
                "release_id": self.release_id,
            },
        )
        self.client.post(
            "/v1/tasks",
            json={"title": "No release", "project_id": self.project_id},
        )
        resp = self.client.get(f"/v1/projects/{self.project_id}/summary")
        s = resp.json()["summary"]
        by_release = {(r["release_id"], r["release_name"]): r for r in s["by_release"]}
        self.assertIn((self.release_id, "0.38"), by_release)
        self.assertEqual(by_release[(self.release_id, "0.38")]["task_count"], 1)
        # Entry for tasks with no release
        self.assertIn((None, None), by_release)
        self.assertEqual(by_release[(None, None)]["task_count"], 1)

    def test_summary_by_workstream(self):
        self.client.post(
            "/v1/tasks",
            json={
                "title": "With ws",
                "project_id": self.project_id,
                "workstream_id": "ws-abc",
            },
        )
        self.client.post(
            "/v1/tasks",
            json={"title": "No ws", "project_id": self.project_id},
        )
        resp = self.client.get(f"/v1/projects/{self.project_id}/summary")
        s = resp.json()["summary"]
        by_ws = {e["workstream_id"]: e for e in s["by_workstream"]}
        self.assertIn("ws-abc", by_ws)
        self.assertEqual(by_ws["ws-abc"]["task_count"], 1)
        self.assertEqual(by_ws["ws-abc"]["open_count"], 1)
        self.assertIn(None, by_ws)
        self.assertEqual(by_ws[None]["task_count"], 1)

    def test_summary_nonexistent_project_returns_404(self):
        resp = self.client.get("/v1/projects/does-not-exist/summary")
        self.assertEqual(resp.status_code, 404)


class TestBulkImport(unittest.TestCase):

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def test_bulk_import_creates_records(self):
        import uuid
        project_id = str(uuid.uuid4())
        task_id = str(uuid.uuid4())
        resp = self.client.post(
            "/v1/import",
            json={
                "projects": [{"id": project_id, "name": "Imported Project", "workspace_id": "W1"}],
                "releases": [],
                "tasks": [
                    {
                        "id": task_id,
                        "title": "Imported task",
                        "project_id": project_id,
                        "status": "closed",
                    }
                ],
            },
        )
        self.assertEqual(resp.status_code, 200)
        body = resp.json()
        self.assertTrue(body["ok"])
        self.assertEqual(body["created"]["projects"], 1)
        self.assertEqual(body["created"]["tasks"], 1)

    def test_bulk_import_is_idempotent(self):
        import uuid
        project_id = str(uuid.uuid4())
        payload = {
            "projects": [{"id": project_id, "name": "Idempotent", "workspace_id": "W1"}],
            "releases": [],
            "tasks": [],
        }
        self.client.post("/v1/import", json=payload)
        resp = self.client.post("/v1/import", json=payload)
        body = resp.json()
        self.assertEqual(body["created"]["projects"], 0)
        self.assertEqual(body["updated"]["projects"], 1)


class TestArtifacts(unittest.TestCase):

    def setUp(self):
        self.client, self.store, self.db_path = _make_client()
        proj = self.client.post(
            "/v1/projects", json={"name": "Studio", "workspace_id": "W1"})
        self.project_id = proj.json()["project"]["id"]
        task = self.client.post(
            "/v1/tasks", json={"title": "Task", "project_id": self.project_id})
        self.task_id = task.json()["task"]["id"]

    def tearDown(self):
        self.store.close()
        os.unlink(self.db_path)

    def _add(self, **body):
        return self.client.post(f"/v1/tasks/{self.task_id}/artifacts", json=body)

    def test_create_and_list(self):
        resp = self._add(artifact_type="comment", content="a note", author="person")
        self.assertEqual(resp.status_code, 201)
        artifact = resp.json()["artifact"]
        self.assertEqual(artifact["artifact_type"], "comment")
        self.assertEqual(artifact["workspace_id"], "W1")

        listed = self.client.get(f"/v1/tasks/{self.task_id}/artifacts")
        self.assertEqual(listed.status_code, 200)
        body = listed.json()
        self.assertEqual(body["task_id"], self.task_id)
        self.assertEqual(len(body["artifacts"]), 1)
        self.assertEqual(body["artifacts"][0]["content"], "a note")

    def test_create_rejects_unknown_type(self):
        resp = self._add(artifact_type="sketch", content="x", author="person")
        self.assertEqual(resp.status_code, 400)

    def test_create_requires_content(self):
        resp = self._add(artifact_type="comment", content="", author="person")
        self.assertEqual(resp.status_code, 400)

    def test_create_refuses_whitespace_only_content(self):
        resp = self._add(artifact_type="comment", content="   \n\t", author="person")
        self.assertEqual(resp.status_code, 400)
        self.assertEqual(resp.json()["error"], "content is required")
        listed = self.client.get(f"/v1/tasks/{self.task_id}/artifacts")
        self.assertEqual(listed.json()["artifacts"], [])

    def test_create_requires_author(self):
        resp = self._add(artifact_type="comment", content="x", author="")
        self.assertEqual(resp.status_code, 400)

    def test_create_on_unknown_task_is_404(self):
        resp = self.client.post(
            "/v1/tasks/no-such-task/artifacts",
            json={"artifact_type": "comment", "content": "x", "author": "person"})
        self.assertEqual(resp.status_code, 404)

    def test_list_on_unknown_task_is_404(self):
        resp = self.client.get("/v1/tasks/no-such-task/artifacts")
        self.assertEqual(resp.status_code, 404)

    def test_get_and_delete(self):
        artifact_id = self._add(
            artifact_type="reference", content="https://example/x",
            author="ws/job").json()["artifact"]["id"]
        got = self.client.get(f"/v1/artifacts/{artifact_id}")
        self.assertEqual(got.status_code, 200)
        self.assertEqual(got.json()["artifact"]["content"], "https://example/x")

        deleted = self.client.delete(f"/v1/artifacts/{artifact_id}")
        self.assertEqual(deleted.status_code, 200)
        self.assertEqual(self.client.get(f"/v1/artifacts/{artifact_id}").status_code, 404)

    def test_delete_nonexistent_is_404(self):
        self.assertEqual(self.client.delete("/v1/artifacts/none").status_code, 404)


if __name__ == "__main__":
    unittest.main()
