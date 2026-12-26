"""Tests for the Jira CSV migration script."""

import csv
import json
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import migrate_jira  # noqa: E402
from migrate_jira import (
    _jira_id_to_uuid,
    _parse_date,
    _read_csv,
    DEFAULT_PRIORITY,
    PRIORITY_MAP,
    STATUS_MAP,
    migrate,
)


def _write_csv(rows, path):
    """Write a list of dicts to a CSV file."""
    if not rows:
        return
    with open(path, "w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)


class TestJiraIdToUuid(unittest.TestCase):

    def test_deterministic(self):
        uid1 = _jira_id_to_uuid("PROJ-123")
        uid2 = _jira_id_to_uuid("PROJ-123")
        self.assertEqual(uid1, uid2)

    def test_different_keys_differ(self):
        self.assertNotEqual(_jira_id_to_uuid("PROJ-1"), _jira_id_to_uuid("PROJ-2"))

    def test_returns_valid_uuid_string(self):
        import uuid
        uid = _jira_id_to_uuid("PROJ-123")
        uuid.UUID(uid)  # should not raise


class TestParseDate(unittest.TestCase):

    def test_parse_iso_format(self):
        result = _parse_date("2024-01-15 10:30:00")
        self.assertIsNotNone(result)
        self.assertIn("2024", result)

    def test_none_on_empty(self):
        self.assertIsNone(_parse_date(""))

    def test_none_on_unparseable(self):
        self.assertIsNone(_parse_date("not a date"))


class TestStatusMap(unittest.TestCase):

    def test_done_maps_to_closed(self):
        self.assertEqual(STATUS_MAP["Done"], "closed")

    def test_in_progress_maps_to_open(self):
        self.assertEqual(STATUS_MAP["In Progress"], "open")

    def test_cancelled_maps_to_closed(self):
        self.assertEqual(STATUS_MAP["Cancelled"], "closed")

    def test_backlog_maps_to_open(self):
        self.assertEqual(STATUS_MAP["Backlog"], "open")

    def test_terminal_aliases_map_to_closed(self):
        for label in ("Won't Fix", "Duplicate", "Invalid", "Rejected",
                      "Released", "Deployed"):
            self.assertEqual(STATUS_MAP[label], "closed", label)


class TestPriorityMap(unittest.TestCase):

    def test_modern_jira_labels(self):
        self.assertEqual(PRIORITY_MAP["Highest"], 2)
        self.assertEqual(PRIORITY_MAP["High"], 1)
        self.assertEqual(PRIORITY_MAP["Medium"], 0)
        self.assertEqual(PRIORITY_MAP["Low"], -1)
        self.assertEqual(PRIORITY_MAP["Lowest"], -2)

    def test_legacy_jira_labels(self):
        self.assertEqual(PRIORITY_MAP["Blocker"], 2)
        self.assertEqual(PRIORITY_MAP["Critical"], 2)
        self.assertEqual(PRIORITY_MAP["Major"], 1)
        self.assertEqual(PRIORITY_MAP["Minor"], -1)
        self.assertEqual(PRIORITY_MAP["Trivial"], -2)

    def test_default_is_medium(self):
        self.assertEqual(DEFAULT_PRIORITY, 0)

    def test_all_values_are_in_range(self):
        for label, value in PRIORITY_MAP.items():
            self.assertTrue(
                -2 <= value <= 2,
                f"{label} maps to {value}, outside [-2, 2]",
            )


class TestReadCsv(unittest.TestCase):

    def test_reads_utf8(self):
        tmp = tempfile.NamedTemporaryFile(
            suffix=".csv", delete=False, mode="w", encoding="utf-8"
        )
        tmp.write("Issue Key,Summary\nPROJ-1,Hello\n")
        tmp.close()
        rows = _read_csv(tmp.name)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["Issue Key"], "PROJ-1")
        os.unlink(tmp.name)


class TestMigrate(unittest.TestCase):
    """Test the migrate() function using dry-run mode to avoid HTTP calls."""

    def _make_csv(self, rows):
        tmp = tempfile.NamedTemporaryFile(
            suffix=".csv", delete=False, mode="w", encoding="utf-8", newline=""
        )
        writer = csv.DictWriter(tmp, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)
        tmp.close()
        return tmp.name

    def test_dry_run_completes_without_error(self):
        rows = [
            {
                "Issue Key": "PROJ-1",
                "Summary": "Add OAuth support",
                "Description": "Details here",
                "Project Name": "Studio",
                "Fix Version/s": "0.38",
                "Status": "Done",
                "Priority": "High",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map=None,
        )
        os.unlink(csv_path)

    def test_dry_run_unknown_priority_does_not_crash(self):
        rows = [
            {
                "Issue Key": "PROJ-2",
                "Summary": "Weird priority",
                "Description": "",
                "Project Name": "Studio",
                "Fix Version/s": "",
                "Status": "Open",
                "Priority": "Showstopper",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map=None,
        )
        os.unlink(csv_path)

    def test_dry_run_skips_rows_without_key(self):
        rows = [
            {
                "Issue Key": "",
                "Summary": "No key task",
                "Description": "",
                "Project Name": "",
                "Fix Version/s": "",
                "Status": "Open",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map=None,
        )
        os.unlink(csv_path)

    def test_issue_type_filter_keeps_only_accepted(self):
        rows = [
            {
                "Issue Key": "AR-1",
                "Summary": "A story",
                "Description": "",
                "Project Name": "Common",
                "Fix Version/s": "",
                "Status": "Open",
                "Priority": "",
                "Issue Type": "Story",
                "Created": "",
                "Updated": "",
            },
            {
                "Issue Key": "AR-2",
                "Summary": "An epic parent",
                "Description": "",
                "Project Name": "Common",
                "Fix Version/s": "",
                "Status": "Open",
                "Priority": "",
                "Issue Type": "Epic",
                "Created": "",
                "Updated": "",
            },
        ]
        csv_path = self._make_csv(rows)
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map=None,
            issue_types={"Story"},
        )
        os.unlink(csv_path)

    def test_issue_type_filter_is_case_insensitive(self):
        rows = [
            {
                "Issue Key": "AR-3",
                "Summary": "Lowercase story type",
                "Description": "",
                "Project Name": "Common",
                "Fix Version/s": "",
                "Status": "Open",
                "Priority": "",
                "Issue Type": "story",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map=None,
            issue_types={"Story"},
        )
        os.unlink(csv_path)

    def test_lowercase_fix_versions_column_is_recognized(self):
        """Newer Jira exports use 'Fix versions' (lowercase v, no slash).

        Regression: earlier the script only looked for 'Fix Version/s' and
        'Fix Versions', so this header was silently dropped and no releases
        were created.
        """
        rows = [
            {
                "Issue key": "STUDIO-350",
                "Summary": "Realtime pattern generation",
                "Description": "...",
                "Project Name": "Studio",
                "Fix versions": "Studio 0.38",
                "Status": "In Progress",
                "Priority": "High",
                "Issue Type": "Story",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        captured: list = []
        original = sys.modules["migrate_jira"]._post_json

        def _capture(url, payload, token, dry_run):
            captured.append((url, payload))
            return original(url, payload, token, dry_run)

        sys.modules["migrate_jira"]._post_json = _capture
        try:
            migrate(
                csv_path=csv_path,
                tracker_url="http://localhost:8030",
                token=None,
                dry_run=True,
                workstream_map=None,
            )
        finally:
            sys.modules["migrate_jira"]._post_json = original
            os.unlink(csv_path)

        release_calls = [
            (u, p) for u, p in captured if u.endswith("/v1/releases")
        ]
        self.assertEqual(
            len(release_calls), 1,
            f"expected one release POST, got {release_calls}",
        )
        self.assertEqual(release_calls[0][1]["name"], "Studio 0.38")

    def test_default_project_name_used_when_csv_lacks_column(self):
        rows = [
            {
                "Issue Key": "PROJ-3",
                "Summary": "No project col",
                "Description": "",
                "Fix Version/s": "",
                "Status": "Open",
                "Priority": "",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map=None,
            default_project_name="Common",
        )
        os.unlink(csv_path)

    def test_workstream_map_resolves_prefix(self):
        rows = [
            {
                "Issue Key": "STUDIO-42",
                "Summary": "Task in Studio",
                "Description": "",
                "Project Name": "Studio",
                "Fix Version/s": "",
                "Status": "Open",
                "Created": "",
                "Updated": "",
            }
        ]
        csv_path = self._make_csv(rows)
        # dry_run so no HTTP calls are made; the workstream resolution is internal
        migrate(
            csv_path=csv_path,
            tracker_url="http://localhost:8030",
            token=None,
            dry_run=True,
            workstream_map={"STUDIO-": "ws-studio-123"},
        )
        os.unlink(csv_path)

    def test_idempotent_uuids(self):
        """Same issue key always produces same task UUID."""
        uid1 = _jira_id_to_uuid("STUDIO-42")
        uid2 = _jira_id_to_uuid("STUDIO-42")
        self.assertEqual(uid1, uid2)



class TestProjectWorkspace(unittest.TestCase):
    """A project the migration creates is owned by the workspace it was given."""

    def test_a_created_project_names_the_workspace(self):
        with patch.object(migrate_jira, "_post_json",
                          return_value={"ok": True, "project": {"id": "p1"}}) as post:
            project_id = migrate_jira._resolve_or_create_project(
                "Framework", {}, "http://tracker", None, False, "W1")
        self.assertEqual("p1", project_id)
        self.assertEqual({"name": "Framework", "workspace_id": "W1"}, post.call_args.args[1])

    def test_an_existing_project_is_reused_without_a_request(self):
        with patch.object(migrate_jira, "_post_json") as post:
            project_id = migrate_jira._resolve_or_create_project(
                "Framework", {"Framework": "p0"}, "http://tracker", None, False, "W1")
        self.assertEqual("p0", project_id)
        post.assert_not_called()


if __name__ == "__main__":
    unittest.main()
