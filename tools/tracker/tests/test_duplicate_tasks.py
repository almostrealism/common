"""Tests for surfacing likely duplicates when an agent files a task.

Agents are told to search for an existing follow-up before filing one, and do
not always do it. Task creation therefore returns the open tasks of the same
project whose titles closely match, flags those filed from the caller's own
workstream, and creates the task only once the caller confirms it is distinct.
The pairs below are of the three kinds a QA review verified as duplicates: two
near-identical titles naming the same method, filed by one workstream days
apart; two titles naming the same two types with the action reworded, from one
workstream; and a reworded title filed by another workstream.
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient

from api import create_http_app
from store import FOLLOW_UP_SOURCE_PREFIX, TrackerStore
from task_title import TaskTitle

# Same workstream, near-identical titles naming the same method.
_SAME_METHOD = ("AudioLibrary.refresh(): overlapping refreshes can double-enqueue recompute jobs",
                "AudioLibrary.refresh() can double-enqueue recompute jobs when refreshes overlap")

# Same workstream, the same two types with the action reworded.
_SAME_TYPES = ("Move VolumeLevel display text and clamping onto GainStage",
               "Move VolumeLevel arithmetic and formatting onto GainStage")

# Another workstream, reworded.
_REWORDED = ("Bound the Slack event dispatch executor queue and handle overload",
             "Slack event dispatch executor has an unbounded queue")


class TaskTitleTests(unittest.TestCase):
    """The title comparison matches each kind of verified pair and little else."""

    def test_each_kind_of_verified_duplicate_pair_matches(self):
        for first, second in (_SAME_METHOD, _SAME_TYPES, _REWORDED):
            with self.subTest(first=first):
                self.assertTrue(TaskTitle(first).resembles(TaskTitle(second)))
                self.assertTrue(TaskTitle(second).resembles(TaskTitle(first)))

    def test_distinct_work_under_a_shared_prefix_does_not_match(self):
        pairs = (
            ("Duplicate finder: centralize content-identity hashing in FileWaveDataProvider",
             "Duplicate finder: add an execute-time last-copy guard to trash()"),
            ("New-type audit: build the candidate index from the base tree",
             "New-type audit: markAudited must prove this session wrote the verdict"),
            ("Dedupe Slack redeliveries by the event's team ID",
             "Handle executor rejection after controller stop() so Slack events are acked"),
        )
        for first, second in pairs:
            with self.subTest(first=first):
                self.assertFalse(TaskTitle(first).resembles(TaskTitle(second)))

    def test_numbered_items_of_one_sequence_do_not_match(self):
        self.assertFalse(TaskTitle("Copy retirement 1/4: reshape inputs in LayerFeatures.into")
                         .resembles(TaskTitle("Copy retirement 2/4: reshape inputs in LayerFeatures.into")))
        self.assertFalse(TaskTitle("Task 1").resembles(TaskTitle("Task 2")))

    def test_one_shared_word_is_never_a_match(self):
        self.assertFalse(TaskTitle("t").resembles(TaskTitle("t")))
        self.assertFalse(TaskTitle("refactor").resembles(TaskTitle("refactor")))

    def test_the_comparison_is_deterministic_and_symmetric(self):
        first, second = _SAME_TYPES
        self.assertEqual(TaskTitle(first).similarity(TaskTitle(second)),
                         TaskTitle(second).similarity(TaskTitle(first)))
        self.assertEqual(1.0, TaskTitle(first).similarity(TaskTitle(first)))


class _FilingTestBase(unittest.TestCase):
    """A fresh store with two projects, and an API client."""

    def setUp(self):
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        tmp.close()
        self.path = tmp.name
        self.store = TrackerStore(self.path)
        self.project = self.store.create_project("Framework")
        self.other_project = self.store.create_project("Application")
        self.client = TestClient(create_http_app(self.store))

    def tearDown(self):
        self.store.close()
        os.unlink(self.path)

    def _source(self, workstream="ws-1", job="job-1"):
        return f"{FOLLOW_UP_SOURCE_PREFIX}{workstream}/{job}"

    def _file(self, title, source, **extra):
        body = {"project_id": self.project["id"], "title": title, "source": source}
        body.update(extra)
        return self.client.post("/v1/follow-up-tasks", json=body)

    def _open_tasks(self):
        return self.store.list_tasks(project_id=self.project["id"], status="open")["tasks"]


class DuplicateFilingTests(_FilingTestBase):
    """Filing through the HTTP API returns likely duplicates before creating."""

    def test_same_workstream_duplicate_is_returned_and_not_created(self):
        earlier = self._file(_SAME_METHOD[0], self._source(job="job-1")).json()["task"]

        resp = self._file(_SAME_METHOD[1], self._source(job="job-2"))

        self.assertEqual(409, resp.status_code, resp.text)
        body = resp.json()
        self.assertFalse(body["ok"])
        self.assertEqual([earlier["id"]], [m["id"] for m in body["possible_duplicates"]])
        self.assertTrue(body["possible_duplicates"][0]["same_workstream"])
        self.assertIn("1 filed from your own workstream", body["error"])
        self.assertEqual(1, len(self._open_tasks()), "no second task was created")

    def test_reworded_action_on_the_same_types_is_held_up(self):
        self._file(_SAME_TYPES[0], self._source(job="job-1"))
        resp = self._file(_SAME_TYPES[1], self._source(job="job-2"))
        self.assertEqual(409, resp.status_code, resp.text)
        self.assertTrue(resp.json()["possible_duplicates"][0]["same_workstream"])

    def test_another_workstreams_match_is_returned_but_not_flagged_as_own(self):
        self._file(_REWORDED[0], self._source(workstream="ws-1"))
        resp = self._file(_REWORDED[1], self._source(workstream="ws-2"))
        self.assertEqual(409, resp.status_code, resp.text)
        match = resp.json()["possible_duplicates"][0]
        self.assertFalse(match["same_workstream"])
        self.assertIn("0 filed from your own workstream", resp.json()["error"])

    def test_a_confirmed_distinct_task_is_created_by_one_further_call(self):
        self._file(_SAME_TYPES[0], self._source(job="job-1"))
        refused = self._file(_SAME_TYPES[1], self._source(job="job-2")).json()

        resp = self._file(_SAME_TYPES[1], self._source(job="job-2"),
                          not_duplicate_of=refused["not_duplicate_of"])

        self.assertEqual(201, resp.status_code, resp.text)
        self.assertEqual(refused["not_duplicate_of"],
                         [m["id"] for m in resp.json()["similar_tasks"]])
        self.assertEqual(2, len(self._open_tasks()))

    def test_unrelated_closed_and_other_project_tasks_do_not_hold_up_filing(self):
        closed = self.store.create_task(title=_SAME_METHOD[0], project_id=self.project["id"],
                                        status="closed")
        self.store.create_task(title=_SAME_METHOD[0], project_id=self.other_project["id"])
        self._file("Cover the empty-input edge case in Tokenizer.split", self._source())

        resp = self._file(_SAME_METHOD[1], self._source(job="job-2"))

        self.assertEqual(201, resp.status_code, resp.text)
        self.assertNotIn("similar_tasks", resp.json())
        self.assertEqual("closed", self.store.get_task(closed["id"])["status"])

    def test_a_malformed_confirmation_is_refused_with_400(self):
        resp = self._file("anything at all", self._source(), not_duplicate_of="abc")
        self.assertEqual(400, resp.status_code)

    def test_agent_tasks_on_the_generic_endpoint_are_checked_too(self):
        self._file(_SAME_METHOD[0], self._source())
        resp = self.client.post("/v1/tasks", json={
            "title": _SAME_METHOD[1], "project_id": self.project["id"],
            "source": self._source(job="job-2")})
        self.assertEqual(409, resp.status_code, resp.text)

    def test_a_persons_task_is_not_held_up(self):
        self._file(_SAME_METHOD[0], self._source())
        resp = self.client.post("/v1/tasks", json={
            "title": _SAME_METHOD[1], "project_id": self.project["id"]})
        self.assertEqual(201, resp.status_code, resp.text)


class GoalDocumentFilingTests(_FilingTestBase):
    """A goal decomposition is not held up by its own tasks for other plan items."""

    _GOALS = "goals:org/app/docs/plans/PLAN.md"

    def _create(self, title, source):
        return self.client.post("/v1/tasks", json={
            "title": title, "project_id": self.project["id"], "source": source,
            "stage": "ready"})

    def test_its_own_task_for_another_plan_item_does_not_hold_it_up(self):
        self.assertEqual(201, self._create(_SAME_TYPES[0], self._GOALS).status_code)
        resp = self._create(_SAME_TYPES[1], self._GOALS)
        self.assertEqual(201, resp.status_code, resp.text)
        self.assertEqual(1, len(resp.json()["similar_tasks"]))

    def test_its_own_task_with_the_same_title_still_holds_it_up(self):
        self._create(_SAME_TYPES[0], self._GOALS)
        resp = self._create(_SAME_TYPES[0], self._GOALS)
        self.assertEqual(409, resp.status_code, resp.text)

    def test_another_sources_match_holds_it_up(self):
        self._file(_SAME_TYPES[0], self._source())
        resp = self._create(_SAME_TYPES[1], self._GOALS)
        self.assertEqual(409, resp.status_code, resp.text)
        self.assertFalse(resp.json()["possible_duplicates"][0]["same_workstream"])


if __name__ == "__main__":
    unittest.main()
