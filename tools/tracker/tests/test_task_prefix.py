"""Tests for resolving a task by the leading characters of its id.

A caller that holds only the short id a listing shows must be able to reach
the task without inventing the rest of the id, and a prefix that names more
than one task must be refused rather than resolved to either.
"""

import os
import sys
import tempfile
import unittest
import uuid

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient  # noqa: E402

from store import TrackerStore  # noqa: E402
from api import create_http_app  # noqa: E402

# Ids are generated per run: two that share their first eight characters,
# and one that shares nothing with them.
_PREFIX = str(uuid.uuid4())[:8]
_FIRST = _PREFIX + "-f4" + str(uuid.uuid4())[11:]
_SECOND = _PREFIX + "-c9" + str(uuid.uuid4())[11:]
_OTHER = next(i for i in iter(lambda: str(uuid.uuid4()), None) if i[0] != _PREFIX[0])


class TestTaskPrefix(unittest.TestCase):

    def setUp(self):
        handle = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        handle.close()
        self.path = handle.name
        self.store = TrackerStore(self.path)
        self.client = TestClient(create_http_app(self.store))
        for task_id in (_FIRST, _SECOND, _OTHER):
            self.store.create_task(title=f"task {task_id}", task_id=task_id)

    def tearDown(self):
        self.store.close()
        os.unlink(self.path)

    def test_store_lists_ids_by_prefix(self):
        self.assertEqual(sorted(self.store.find_task_ids_by_prefix(_PREFIX)), sorted([_FIRST, _SECOND]))
        self.assertEqual(self.store.find_task_ids_by_prefix(_PREFIX + "-f4"), [_FIRST])
        self.assertEqual(self.store.find_task_ids_by_prefix(_PREFIX[:4] + "%"), [])
        self.assertEqual(self.store.find_task_ids_by_prefix(""), [])

    def test_unique_prefix_returns_the_task(self):
        resp = self.client.get(f"/v1/tasks/{_OTHER[:7]}")
        self.assertEqual(resp.status_code, 200)
        body = resp.json()
        self.assertEqual(body["task"]["id"], _OTHER)
        self.assertEqual(body["resolved_from_prefix"], _OTHER[:7])

    def test_ambiguous_prefix_is_refused_with_the_matches(self):
        resp = self.client.get(f"/v1/tasks/{_PREFIX}")
        self.assertEqual(resp.status_code, 409)
        body = resp.json()
        self.assertFalse(body["ok"])
        self.assertEqual(body["refusal"], "ambiguous-prefix")
        self.assertEqual(sorted(body["matches"]), sorted([_FIRST, _SECOND]))

    def test_invented_completion_of_a_real_prefix_is_not_found(self):
        resp = self.client.get(f"/v1/tasks/{_SECOND[:24]}{'0' * 12}")
        self.assertEqual(resp.status_code, 404)

    def test_short_or_non_hex_prefix_is_not_resolved(self):
        self.assertEqual(self.client.get(f"/v1/tasks/{_OTHER[:5]}").status_code, 404)
        self.assertEqual(self.client.get("/v1/tasks/zzzzzzzz").status_code, 404)

    def test_exact_id_still_wins(self):
        body = self.client.get(f"/v1/tasks/{_FIRST}").json()
        self.assertEqual(body["task"]["id"], _FIRST)
        self.assertNotIn("resolved_from_prefix", body)


if __name__ == "__main__":
    unittest.main()
