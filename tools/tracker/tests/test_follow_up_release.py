"""Tests for the release a follow-up task goes into.

A follow-up task whose filer names no release goes into the release after the
one its workstream is working on: the next patch, minor or major version of
the current release's name, whichever exists first in the same project, and the
current release itself when none does. An explicit release always wins.
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient

from store import TrackerStore, FOLLOW_UP_SOURCE_PREFIX, next_release_names
from api import create_http_app

# A timestamp after any the store assigns, so a task created with it is the most recently updated.
LATER = "2999-01-01T00:00:00+00:00"


class NextReleaseNamesTests(unittest.TestCase):
    """The standard version increments of a release name, smallest first."""

    def test_a_two_part_version_tries_the_next_minor_then_the_next_major(self):
        self.assertEqual(["Common 0.79", "Common 1.0"], next_release_names("Common 0.78"))

    def test_a_three_part_version_tries_patch_then_minor_then_major(self):
        self.assertEqual(["Common 0.78.2", "Common 0.79.0", "Common 1.0"],
                         next_release_names("Common 0.78.1"))

    def test_the_increment_is_numeric_not_textual(self):
        self.assertEqual(["Common 0.100", "Common 1.0"], next_release_names("Common 0.99"))

    def test_digits_in_the_prefix_are_kept(self):
        self.assertEqual(["Engine2 v3.5", "Engine2 v4.0"], next_release_names("Engine2 v3.4"))

    def test_a_bare_version_has_an_empty_prefix(self):
        self.assertEqual(["2.1", "3.0"], next_release_names("2.0"))

    def test_a_name_without_a_two_or_three_part_version_has_no_successor(self):
        for name in ("Backlog", "Common 7", "Common 1.2.3.4", "", None):
            self.assertEqual([], next_release_names(name), name)


class FollowUpReleaseTests(unittest.TestCase):
    """A follow-up filed with no release goes into the next existing release."""

    def setUp(self):
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        tmp.close()
        self.path = tmp.name
        self.store = TrackerStore(self.path)
        self.project = self.store.create_project("Common")
        self.client = TestClient(create_http_app(self.store))

    def tearDown(self):
        self.store.close()
        os.unlink(self.path)

    def _release(self, name, project=None):
        return self.store.create_release(name, (project or self.project)["id"])

    def _working_on(self, release, workstream="ws-1", **kwargs):
        """Link a task in *release* to *workstream*, as a claim does: an open,
        ready task. *kwargs* override those fields to build a task that is not
        an active claim."""
        fields = {"status": "open", "stage": "ready", **kwargs}
        return self.store.create_task(title="originating work", project_id=self.project["id"],
                                      release_id=release["id"], workstream_id=workstream,
                                      **fields)

    def _file(self, release_id=None, workstream="ws-1"):
        result = self.store.file_follow_up_task(
            title="follow-up", source=f"{FOLLOW_UP_SOURCE_PREFIX}{workstream}/job-1",
            project_id=self.project["id"], release_id=release_id)
        self.assertEqual("ok", result["status"], result)
        return result["task"]["release_id"]

    def test_a_two_part_release_is_followed_by_the_next_minor(self):
        current = self._release("Common 0.78")
        following = self._release("Common 0.79")
        self._release("Common 1.0")
        self._working_on(current)
        self.assertEqual(following["id"], self._file())

    def test_a_three_part_release_prefers_the_next_patch(self):
        current = self._release("Common 0.78.1")
        patch = self._release("Common 0.78.2")
        self._release("Common 0.79.0")
        self._working_on(current)
        self.assertEqual(patch["id"], self._file())

    def test_a_three_part_release_falls_back_to_the_next_minor_then_major(self):
        current = self._release("Common 0.78.1")
        major = self._release("Common 1.0")
        self._working_on(current)
        self.assertEqual(major["id"], self._file())
        minor = self._release("Common 0.79.0")
        self.assertEqual(minor["id"], self._file())

    def test_a_missing_next_release_keeps_the_current_release(self):
        current = self._release("Common 0.78")
        self._working_on(current)
        self.assertEqual(current["id"], self._file())

    def test_a_release_with_another_prefix_is_not_the_next_release(self):
        current = self._release("Common 0.78")
        self._release("Studio 0.79")
        self._release("common 0.79")
        self._working_on(current)
        self.assertEqual(current["id"], self._file())

    def test_a_next_release_in_another_project_is_not_used(self):
        current = self._release("Common 0.78")
        self._release("Common 0.79", self.store.create_project("Other"))
        self._working_on(current)
        self.assertEqual(current["id"], self._file())

    def test_an_explicit_release_wins(self):
        current = self._release("Common 0.78")
        self._release("Common 0.79")
        chosen = self._release("Common 2.0")
        self._working_on(current)
        self.assertEqual(chosen["id"], self._file(release_id=chosen["id"]))
        self.assertEqual(current["id"], self._file(release_id=current["id"]))

    def test_a_later_backlog_task_linked_to_the_workstream_does_not_set_the_release(self):
        current = self._release("Common 0.78")
        following = self._release("Common 0.79")
        other = self._release("Common 2.0")
        self._release("Common 2.1")
        self._working_on(current)
        self._working_on(other, stage="backlog", created_at=LATER)
        self.assertEqual(following["id"], self._file())

    def test_a_later_closed_task_of_the_workstream_does_not_set_the_release(self):
        current = self._release("Common 0.78")
        following = self._release("Common 0.79")
        old = self._release("Common 0.70")
        self._release("Common 0.71")
        self._working_on(current)
        self._working_on(old, status="closed", created_at=LATER)
        self.assertEqual(following["id"], self._file())

    def test_a_workstream_with_only_inactive_tasks_files_without_a_release(self):
        current = self._release("Common 0.78")
        self._release("Common 0.79")
        self._working_on(current, stage="backlog")
        self._working_on(current, status="closed")
        self.assertIsNone(self._file())

    def test_a_workstream_working_on_no_release_files_without_one(self):
        self._release("Common 0.78")
        self.assertIsNone(self._file(workstream="ws-unlinked"))

    def test_the_planner_task_create_path_uses_the_same_default(self):
        current = self._release("Common 0.78")
        following = self._release("Common 0.79")
        self._working_on(current)
        resp = self.client.post("/v1/tasks", json={
            "title": "t", "project_id": self.project["id"],
            "source": f"{FOLLOW_UP_SOURCE_PREFIX}ws-1/job-2"})
        self.assertEqual(201, resp.status_code, resp.text)
        self.assertEqual(following["id"], resp.json()["task"]["release_id"])

    def test_a_task_a_person_writes_gets_no_default_release(self):
        current = self._release("Common 0.78")
        self._release("Common 0.79")
        self._working_on(current)
        task = self.store.create_task(title="t", project_id=self.project["id"])
        self.assertIsNone(task["release_id"])

    def test_the_follow_up_endpoint_uses_the_default(self):
        current = self._release("Common 0.78")
        following = self._release("Common 0.79")
        self._working_on(current)
        resp = self.client.post("/v1/follow-up-tasks", json={
            "project_id": self.project["id"], "title": "t",
            "source": f"{FOLLOW_UP_SOURCE_PREFIX}ws-1/job-3"})
        self.assertEqual(201, resp.status_code, resp.text)
        self.assertEqual(following["id"], resp.json()["task"]["release_id"])


if __name__ == "__main__":
    unittest.main()
