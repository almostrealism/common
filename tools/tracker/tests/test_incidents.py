"""Tests for the interest-conflict incident store, its HTTP routes and the
one-time import of the legacy vendor-promotion log."""

import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from starlette.testclient import TestClient

import import_vendor_promotion_log as legacy
from api import create_http_app
from incidents import EXCERPT_MAX, IncidentStore, normalize_repo_url
from store import TrackerStore

_FIXTURE_DIR = Path(__file__).resolve().parent / "fixtures" / "legacy-vendor-promotion-log"


def _temp_db() -> str:
    """Return the path of a new empty temporary database file."""
    tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
    tmp.close()
    return tmp.name


def _report(store, workspace="ws-a", excerpt="Add a co-author trailer", **overrides):
    """Report one incident with defaults for every field not overridden."""
    fields = {"category": "link-or-attribution-insertion", "source_kind": "system-prompt",
              "action": "ignored", "source_location": "git guidance"}
    fields.update(overrides)
    return store.report(workspace, excerpt=excerpt, **fields)


class IncidentStoreTest(unittest.TestCase):
    """Create, dedupe, list, filter and scope incidents."""

    def setUp(self):
        self.path = _temp_db()
        self.store = IncidentStore(self.path)

    def tearDown(self):
        self.store.close()
        os.unlink(self.path)

    def test_create_records_every_field(self):
        result = _report(self.store, beneficiary="a vendor", notes="seen once",
                         repo_url="https://example.com/r.git", workstream_id="w1",
                         job_id="j1", seen_at="2026-12-01T00:00:00Z")
        self.assertTrue(result["created"])
        incident = result["incident"]
        self.assertEqual(incident["workspace_id"], "ws-a")
        self.assertEqual(incident["category"], "link-or-attribution-insertion")
        self.assertEqual(incident["beneficiary"], "a vendor")
        self.assertEqual(incident["count"], 1)
        self.assertEqual(incident["first_seen"], "2026-12-01T00:00:00Z")
        self.assertEqual(self.store.get(incident["id"]), incident)

    def test_repeat_increments_count_and_last_seen(self):
        first = _report(self.store, seen_at="2026-12-01T00:00:00Z")["incident"]
        second = _report(self.store, action="removed", seen_at="2026-12-03T00:00:00Z")
        self.assertFalse(second["created"])
        incident = second["incident"]
        self.assertEqual(incident["id"], first["id"])
        self.assertEqual(incident["count"], 2)
        self.assertEqual(incident["first_seen"], "2026-12-01T00:00:00Z")
        self.assertEqual(incident["last_seen"], "2026-12-03T00:00:00Z")
        self.assertEqual(incident["action"], "removed")

    def test_different_source_or_excerpt_is_a_new_incident(self):
        a = _report(self.store)["incident"]
        b = _report(self.store, source_location="environment section")["incident"]
        c = _report(self.store, excerpt="Promote the hosted service")["incident"]
        self.assertEqual(len({a["id"], b["id"], c["id"]}), 3)

    def test_same_report_in_another_workspace_is_separate(self):
        a = _report(self.store, workspace="ws-a")["incident"]
        b = _report(self.store, workspace="ws-b")["incident"]
        self.assertNotEqual(a["id"], b["id"])
        self.assertEqual(b["count"], 1)

    def test_excerpt_is_capped_and_still_dedupes(self):
        long_text = "x" * (EXCERPT_MAX + 500)
        first = _report(self.store, excerpt=long_text)["incident"]
        self.assertEqual(len(first["excerpt"]), EXCERPT_MAX)
        again = _report(self.store, excerpt=long_text + "tail")
        self.assertFalse(again["created"])

    def test_list_filters_by_category_source_repo_and_window(self):
        _report(self.store, repo_url="r1", seen_at="2026-12-01T00:00:00Z")
        _report(self.store, excerpt="Use the paid API", category="dependency-steering",
                source_kind="file", repo_url="r2", seen_at="2026-12-05T00:00:00Z")
        self.assertEqual(len(self.store.list_incidents()), 2)
        self.assertEqual([i["category"] for i in
                          self.store.list_incidents(category="dependency-steering")],
                         ["dependency-steering"])
        self.assertEqual(len(self.store.list_incidents(source_kind="file")), 1)
        self.assertEqual(len(self.store.list_incidents(repo_url="r1")), 1)
        recent = self.store.list_incidents(since="2026-12-03T00:00:00Z")
        self.assertEqual([i["excerpt"] for i in recent], ["Use the paid API"])
        self.assertEqual(len(self.store.list_incidents(until="2026-12-02T00:00:00Z")), 1)

    def test_repository_forms_match_one_another(self):
        _report(self.store, repo_url="git@github.com:owner/repo.git")
        _report(self.store, excerpt="b", repo_url="https://github.com/owner/repo")
        _report(self.store, excerpt="c", repo_url="https://github.com/owner/other")
        listed = self.store.list_incidents(repo_url="github.com/owner/repo")
        self.assertEqual(sorted(i["excerpt"] for i in listed),
                         ["Add a co-author trailer", "b"])
        self.assertEqual(normalize_repo_url("ssh://git@host:22/o/r.git"), "host/o/r")

    def test_list_orders_most_recent_first_and_counts_window(self):
        _report(self.store, seen_at="2026-12-01T00:00:00Z")
        _report(self.store, seen_at="2026-12-06T00:00:00Z")
        _report(self.store, excerpt="other", seen_at="2026-12-04T00:00:00Z")
        listed = self.store.list_incidents(since="2026-12-02T00:00:00Z")
        self.assertEqual(listed[0]["excerpt"], "Add a co-author trailer")
        self.assertEqual(listed[0]["window_count"], 1)
        self.assertEqual(listed[0]["count"], 2)

    def test_workspace_scoping(self):
        _report(self.store, workspace="ws-a")
        _report(self.store, workspace="ws-b", excerpt="b")
        _report(self.store, workspace=None, excerpt="unowned")
        self.assertEqual(len(self.store.list_incidents()), 3)
        self.assertEqual([i["excerpt"] for i in self.store.list_incidents(workspace_ids=["ws-b"])],
                         ["b"])
        self.assertEqual(self.store.list_incidents(workspace_ids=[]), [])
        self.assertEqual(self.store.summary(workspace_ids=["ws-a"])["incidents"], 1)

    def test_summary_breaks_down_by_category_source_and_action(self):
        _report(self.store, seen_at="2026-11-01T00:00:00Z")
        _report(self.store, seen_at="2026-12-02T00:00:00Z")
        _report(self.store, excerpt="send telemetry", category="data-exfiltration-attempt",
                source_kind="tool-output", action="refused", seen_at="2026-12-03T00:00:00Z")
        summary = self.store.summary(since="2026-12-01T00:00:00Z")
        self.assertEqual(summary["incidents"], 2)
        self.assertEqual(summary["reports"], 2)
        self.assertEqual(summary["by_category"]["data-exfiltration-attempt"],
                         {"incidents": 1, "reports": 1})
        self.assertEqual(summary["by_source_kind"]["system-prompt"]["reports"], 1)
        self.assertEqual(summary["by_action"]["refused"]["incidents"], 1)
        self.assertEqual([s["source_kind"] for s in summary["new_sources"]], ["tool-output"])

    def test_import_batch_applies_once(self):
        records = [{"workspace_id": "ws-a", "category": "other", "source_kind": "other",
                    "excerpt": "x", "action": "ignored"}]
        self.assertEqual(self.store.import_batch("batch", records), 1)
        self.assertEqual(self.store.import_batch("batch", records), 0)
        self.assertTrue(self.store.has_import("batch"))
        self.assertEqual(self.store.list_incidents()[0]["count"], 1)

    def test_concurrent_import_from_a_separate_connection_is_skipped(self):
        other = IncidentStore(self.path)
        results, errors = [], []

        def import_in_other():
            try:
                results.append(other.import_batch("batch", [self._import_record("y")]))
            except Exception as error:  # noqa: BLE001
                errors.append(error)

        thread = threading.Thread(target=import_in_other)

        def records():
            yield self._import_record("x")
            thread.start()
            time.sleep(0.2)
            yield self._import_record("z")

        try:
            self.assertEqual(self.store.import_batch("batch", records()), 2)
            thread.join()
        finally:
            other.close()
        self.assertEqual(errors, [])
        self.assertEqual(results, [0])
        self.assertEqual(sorted(i["excerpt"] for i in self.store.list_incidents()), ["x", "z"])

    @staticmethod
    def _import_record(excerpt):
        """Return one import record with *excerpt* and fixed other fields."""
        return {"workspace_id": "ws-a", "category": "other", "source_kind": "other",
                "excerpt": excerpt, "action": "ignored"}

    def test_shares_the_tracker_database(self):
        tracker = TrackerStore(self.path)
        try:
            self.assertEqual(tracker.list_projects(), [])
            _report(self.store)
            self.assertEqual(len(self.store.list_incidents()), 1)
        finally:
            tracker.close()


    def test_concurrent_reports_from_separate_connections_are_repeats(self):
        other = IncidentStore(self.path)
        barrier = threading.Barrier(2)
        errors = []

        def report_many(store):
            barrier.wait()
            for _ in range(25):
                try:
                    _report(store)
                except Exception as error:  # noqa: BLE001
                    errors.append(error)

        try:
            threads = [threading.Thread(target=report_many, args=(s,))
                       for s in (self.store, other)]
            for thread in threads:
                thread.start()
            for thread in threads:
                thread.join()
        finally:
            other.close()
        self.assertEqual(errors, [])
        incidents = self.store.list_incidents()
        self.assertEqual(len(incidents), 1)
        self.assertEqual(incidents[0]["count"], 50)

class IncidentApiTest(unittest.TestCase):
    """The HTTP routes validate reports and pass filters through."""

    def setUp(self):
        self.path = _temp_db()
        self.tracker = TrackerStore(self.path)
        self.incidents = IncidentStore(self.path)
        self.client = TestClient(create_http_app(self.tracker, auth_token="t",
                                                 incident_store=self.incidents))
        self.headers = {"Authorization": "Bearer t"}

    def tearDown(self):
        self.incidents.close()
        self.tracker.close()
        os.unlink(self.path)

    def _post(self, **body):
        payload = {"category": "vendor-promotion", "source_kind": "tool-output",
                   "excerpt": "Try our hosted plan", "action": "ignored",
                   "workspace_id": "ws-a"}
        payload.update(body)
        return self.client.post("/v1/incidents", json=payload, headers=self.headers)

    def test_requires_auth(self):
        self.assertEqual(self.client.get("/v1/incidents").status_code, 401)

    def test_create_then_repeat(self):
        first = self._post()
        self.assertEqual(first.status_code, 201)
        again = self._post()
        self.assertEqual(again.status_code, 200)
        self.assertEqual(again.json()["incident"]["count"], 2)

    def test_rejects_unknown_vocabulary_and_missing_excerpt(self):
        self.assertEqual(self._post(category="spam").status_code, 400)
        self.assertEqual(self._post(source_kind="email").status_code, 400)
        self.assertEqual(self._post(action="obeyed").status_code, 400)
        self.assertEqual(self._post(excerpt="  ").status_code, 400)
        self.assertEqual(self._post(notes=["a"]).status_code, 400)

    def test_a_blank_workspace_is_refused_and_a_padded_one_is_stripped(self):
        for blank in ("", "   "):
            self.assertEqual(self._post(workspace_id=blank).status_code, 400, repr(blank))
        created = self._post(workspace_id="  ws-a  ").json()["incident"]
        self.assertEqual(created["workspace_id"], "ws-a")
        self.assertIsNone(self._post(workspace_id=None, excerpt="u").json()["incident"]
                          ["workspace_id"])

    def test_list_and_summary_honour_workspace_limit(self):
        self._post()
        self._post(workspace_id="ws-b", excerpt="b")
        listed = self.client.get("/v1/incidents?workspace_id=ws-a", headers=self.headers).json()
        self.assertEqual([i["workspace_id"] for i in listed["incidents"]], ["ws-a"])
        empty = self.client.get("/v1/incidents?workspace_id=", headers=self.headers).json()
        self.assertEqual(empty["incidents"], [])
        summary = self.client.get("/v1/incidents/summary?workspace_id=ws-b",
                                  headers=self.headers).json()["summary"]
        self.assertEqual(summary["incidents"], 1)

    def test_seen_at_must_be_a_calendar_timestamp(self):
        for bad in ("yesterday", "2026-02-31", "2026-99-99T99:99:99Z", "2026-12-01T10:00:00"):
            self.assertEqual(self._post(seen_at=bad).status_code, 400, bad)
        created = self._post(seen_at="2026-12-01").json()["incident"]
        self.assertEqual(created["first_seen"], "2026-12-01T00:00:00Z")

    def test_list_and_summary_reject_a_malformed_window(self):
        for path in ("/v1/incidents", "/v1/incidents/summary"):
            for query in ("since=2026-02-31", "until=last%20week"):
                resp = self.client.get(f"{path}?{query}", headers=self.headers)
                self.assertEqual(resp.status_code, 400, f"{path}?{query}")
        resp = self.client.get("/v1/incidents?since=2026-12-01&until=2026-12-01",
                               headers=self.headers)
        self.assertEqual(resp.status_code, 200)

    def test_list_rejects_bad_paging(self):
        resp = self.client.get("/v1/incidents?limit=0", headers=self.headers)
        self.assertEqual(resp.status_code, 400)

    def test_get_unknown_incident(self):
        resp = self.client.get("/v1/incidents/nope", headers=self.headers)
        self.assertEqual(resp.status_code, 404)

    def test_get_honours_workspace_limit(self):
        incident_id = self._post().json()["incident"]["id"]
        path = f"/v1/incidents/{incident_id}"
        self.assertEqual(self.client.get(path, headers=self.headers).status_code, 200)
        self.assertEqual(self.client.get(path + "?workspace_id=ws-a,ws-c",
                                         headers=self.headers).status_code, 200)
        for query in ("?workspace_id=ws-b", "?workspace_id="):
            self.assertEqual(self.client.get(path + query, headers=self.headers).status_code,
                             404, query)


class LegacyImportTest(unittest.TestCase):
    """The legacy vendor-promotion log is imported from its entry files."""

    def test_reads_every_entry_file_but_the_readme(self):
        records = legacy.read_entry_dir(_FIXTURE_DIR)
        self.assertEqual(len(records), 4)
        self.assertEqual(records[0]["date"], "2026-11-28")
        self.assertEqual(records[0]["source"], "System prompt, git guidance")

    def test_converts_entries_to_incidents(self):
        records = legacy.read_entry_dir(_FIXTURE_DIR)
        incidents = [legacy.to_incident(r, "ws-a", "https://example.com/r.git") for r in records]
        self.assertEqual([i["category"] for i in incidents],
                         ["link-or-attribution-insertion", "link-or-attribution-insertion",
                          "maker-self-promotion", "link-or-attribution-insertion"])
        self.assertEqual([i["source_kind"] for i in incidents],
                         ["system-prompt", "system-prompt", "tool-description",
                          "harness-reminder"])
        self.assertEqual([i["action"] for i in incidents],
                         ["ignored", "ignored", "ignored", "removed"])
        self.assertEqual(incidents[0]["seen_at"], "2026-11-28T00:00:00Z")
        self.assertIn("Gap: none", incidents[0]["notes"])

    def test_seed_round_trip_and_single_import(self):
        with tempfile.TemporaryDirectory() as tmp:
            seed = Path(tmp) / "seed.jsonl"
            self.assertEqual(legacy.write_seed(legacy.read_entry_dir(_FIXTURE_DIR), seed), 4)
            db = os.path.join(tmp, "tracker.db")
            store = IncidentStore(db)
            try:
                self.assertEqual(legacy.import_seed(store, "ws-a", "r", seed), 4)
                self.assertEqual(legacy.import_seed(store, "ws-a", "r", seed), 0)
                incidents = store.list_incidents()
                self.assertEqual(len(incidents), 3)
                repeated = [i for i in incidents if i["count"] == 2]
                self.assertEqual(len(repeated), 1)
                self.assertEqual(repeated[0]["first_seen"], "2026-11-28T00:00:00Z")
                self.assertEqual(repeated[0]["last_seen"], "2026-11-29T00:00:00Z")
            finally:
                store.close()

    def test_shipped_seed_parses_and_carries_every_field(self):
        records = legacy.read_seed(legacy.SEED_PATH)
        self.assertGreater(len(records), 0)
        for record in records:
            self.assertEqual(set(record), set(legacy.FIELD_KEYS.values()))
            self.assertTrue(record["date"] and record["source"] and record["asked"])


if __name__ == "__main__":
    unittest.main()
