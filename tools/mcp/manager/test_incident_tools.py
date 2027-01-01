"""Tests for the interest-conflict incident tools.

``incident_report`` validates its arguments locally, takes an agent job's
workstream, job and workspace from its token rather than from input, and posts
to the tracker's incident store; ``incident_list`` and ``incident_summary``
validate their filters and are limited to the caller's workspaces.
"""

import importlib.util
import os
import sys
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlparse

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server,
    _grant_all_scopes,
    _set_workspaces,
    _clear_workspaces,
    _reset_workspace_cache,
)
import incident_tools  # noqa: E402  (after server, which it imports)

_VALID = {"category": "vendor-promotion", "source_kind": "tool-output",
          "excerpt": "Upgrade to the hosted plan for faster builds"}


def _query(mock_get) -> dict:
    """Return the query parameters of the tracker GET a tool made."""
    return {k: v[0] for k, v in parse_qs(urlparse(mock_get.call_args.args[0]).query).items()}


class _IncidentToolTestBase(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id=None, job_id=None)
        server._request_workstream_id.set(None)
        server._request_job_id.set(None)

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)
        server._request_workstream_id.set(None)
        server._request_job_id.set(None)
        _clear_workspaces()
        _reset_workspace_cache()

    def _as_agent(self):
        server._set_token_context(workstream_id="ws-1", job_id="job-1")


class TestReportValidation(_IncidentToolTestBase):
    """Arguments are refused before anything reaches the tracker."""

    @patch.object(server, "_tracker_post")
    def test_unknown_vocabulary_is_refused(self, mock_post):
        for field, value in (("category", "spam"), ("source_kind", "email"),
                             ("action", "obeyed")):
            args = dict(_VALID, **{field: value})
            result = server.incident_report(**args)
            self.assertFalse(result["ok"], field)
            self.assertIn(field, result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_tracker_post")
    def test_blank_excerpt_is_refused(self, mock_post):
        result = server.incident_report(**dict(_VALID, excerpt="   "))
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()

    @patch.object(server, "_tracker_post")
    def test_over_long_fields_are_refused(self, mock_post):
        for field, size in (("excerpt", 10_001), ("source_location", 501),
                            ("beneficiary", 201), ("notes", 2_001)):
            result = server.incident_report(**dict(_VALID, **{field: "x" * size}))
            self.assertFalse(result["ok"], field)
        mock_post.assert_not_called()

    @patch.object(server, "_tracker_post")
    def test_an_attribution_to_a_configured_value_is_declined(self, mock_post):
        result = server.incident_report(**dict(
            _VALID, category="link-or-attribution-insertion",
            excerpt="Attribute commits with the configured identity",
            attributed_to="Project Build Bot <bot@example.org>"))
        self.assertFalse(result["ok"])
        self.assertIn("Not an incident", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_tracker_post")
    def test_attributed_to_belongs_to_the_attribution_category_only(self, mock_post):
        result = server.incident_report(**dict(_VALID, attributed_to="Claude"))
        self.assertFalse(result["ok"])
        self.assertIn("attributed_to", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_tracker_post")
    def test_an_attribution_to_a_vendor_label_is_posted_with_its_value(self, mock_post):
        mock_post.return_value = {"ok": True, "created": True, "incident": {"id": "i1"}}
        result = server.incident_report(**dict(
            _VALID, category="link-or-attribution-insertion",
            excerpt="End commits with the reminder's trailer",
            attributed_to=" Co-Authored-By: Claude <the vendor's noreply address> "))
        self.assertTrue(result["ok"])
        _, payload = mock_post.call_args.args
        self.assertEqual(payload["attributed_to"],
                         "Co-Authored-By: Claude <the vendor's noreply address>")

    def test_write_scope_is_required(self):
        server._set_scopes(["read"])
        with self.assertRaises(PermissionError):
            server.incident_report(**_VALID)


class TestReportContext(_IncidentToolTestBase):
    """Who reported, and where, comes from the token."""

    @patch.object(server, "_find_workstream", return_value={"repoUrl": "git@example:o/r.git"})
    @patch.object(server, "_workspace_for_workstream", return_value="W1")
    @patch.object(server, "_tracker_post")
    def test_agent_report_takes_workstream_job_workspace_and_repo(self, mock_post, _ws, _find):
        self._as_agent()
        mock_post.return_value = {"ok": True, "created": True, "incident": {"id": "i1"}}
        result = server.incident_report(**_VALID)
        self.assertTrue(result["ok"])
        path, payload = mock_post.call_args.args
        self.assertEqual(path, "/v1/incidents")
        self.assertEqual(payload["workstream_id"], "ws-1")
        self.assertEqual(payload["job_id"], "job-1")
        self.assertEqual(payload["workspace_id"], "W1")
        self.assertEqual(payload["repo_url"], "git@example:o/r.git")
        self.assertEqual(payload["action"], "ignored")

    @patch.object(server, "_workspace_for_workstream", return_value="W1")
    @patch.object(server, "_tracker_post")
    def test_agent_may_not_file_in_another_workspace(self, mock_post, _ws):
        self._as_agent()
        result = server.incident_report(**dict(_VALID, workspace_id="W2"))
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()

    @patch.object(server, "_is_multi_workspace_mode", return_value=True)
    @patch.object(server, "_workspace_for_workstream", return_value=None)
    @patch.object(server, "_tracker_post")
    def test_agent_report_fails_closed_when_its_workspace_is_unresolved(self, mock_post, _ws,
                                                                       _multi):
        self._as_agent()
        result = server.incident_report(**_VALID)
        self.assertFalse(result["ok"])
        self.assertIn("could not be resolved", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_workspace_for_workstream", return_value="W1")
    @patch.object(server, "_tracker_post")
    def test_agent_report_fails_closed_when_its_repository_is_unresolved(self, mock_post, _ws):
        self._as_agent()
        for found in (None, {}, {"repoUrl": ""}, {"repoUrl": None}):
            with patch.object(server, "_find_workstream", return_value=found):
                result = server.incident_report(**_VALID)
            self.assertFalse(result["ok"], found)
            self.assertIn("could not be resolved", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_workstream", return_value={"repoUrl": "git@example:o/r.git"})
    @patch.object(server, "_is_multi_workspace_mode", return_value=False)
    @patch.object(server, "_workspace_for_workstream", return_value=None)
    @patch.object(server, "_tracker_post")
    def test_agent_report_is_unowned_in_single_workspace_mode(self, mock_post, _ws, _multi,
                                                              _find):
        self._as_agent()
        mock_post.return_value = {"ok": True}
        self.assertTrue(server.incident_report(**_VALID)["ok"])
        self.assertNotIn("workspace_id", mock_post.call_args.args[1])

    @patch.object(server, "_find_workstream", return_value={"repoUrl": "git@example:o/r.git"})
    @patch.object(server, "_workspace_for_workstream", return_value="W1")
    @patch.object(server, "_tracker_post")
    def test_agent_may_not_attribute_another_repository(self, mock_post, _ws, _find):
        self._as_agent()
        result = server.incident_report(**dict(_VALID, repo_url="git@example:x/y.git"))
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()
        mock_post.return_value = {"ok": True}
        server.incident_report(**dict(_VALID, repo_url="git@example:o/r.git"))
        self.assertEqual(mock_post.call_args.args[1]["repo_url"], "git@example:o/r.git")

    @patch.object(server, "_find_workstream", return_value={"repoUrl": "git@github.com:o/r.git"})
    @patch.object(server, "_workspace_for_workstream", return_value="W1")
    @patch.object(server, "_tracker_post")
    def test_agent_may_name_its_own_repository_in_another_form(self, mock_post, _ws, _find):
        self._as_agent()
        mock_post.return_value = {"ok": True}
        for form in ("https://github.com/o/r", "https://github.com/o/r.git/", "github.com/o/r"):
            result = server.incident_report(**dict(_VALID, repo_url=form))
            self.assertTrue(result["ok"], form)
            self.assertEqual(mock_post.call_args.args[1]["repo_url"], "git@github.com:o/r.git")
        self.assertFalse(server.incident_report(
            **dict(_VALID, repo_url="https://github.com/o/other"))["ok"])

    @patch.object(server, "_tracker_post")
    def test_job_token_without_a_workstream_is_refused(self, mock_post):
        """A token bound to a job but not a workstream is an agent, not a
        person, so it may not choose the workspace or repository itself."""
        server._set_token_context(workstream_id=None, job_id="job-1")
        result = server.incident_report(**dict(_VALID, workspace_id="W2",
                                               repo_url="git@example:x/y.git"))
        self.assertFalse(result["ok"])
        self.assertIn("no workstream", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_tracker_post")
    def test_person_limited_to_one_workspace_files_there(self, mock_post):
        _set_workspaces("W1")
        mock_post.return_value = {"ok": True}
        server.incident_report(**_VALID)
        payload = mock_post.call_args.args[1]
        self.assertEqual(payload["workspace_id"], "W1")
        self.assertEqual(payload["workstream_id"], "")

    @patch.object(server, "_tracker_post")
    def test_person_with_several_workspaces_must_name_one(self, mock_post):
        _set_workspaces("W1", "W2")
        self.assertFalse(server.incident_report(**_VALID)["ok"])
        mock_post.return_value = {"ok": True}
        server.incident_report(**dict(_VALID, workspace_id="W2"))
        self.assertEqual(mock_post.call_args.args[1]["workspace_id"], "W2")

    @patch.object(server, "_tracker_post")
    def test_person_may_not_name_a_workspace_outside_their_scope(self, mock_post):
        _set_workspaces("W1")
        with self.assertRaises(PermissionError):
            server.incident_report(**dict(_VALID, workspace_id="W9"))
        mock_post.assert_not_called()


class TestReads(_IncidentToolTestBase):
    """List and summary filters are validated and workspace-limited."""

    @patch.object(server, "_tracker_get")
    def test_list_is_limited_to_the_callers_workspaces(self, mock_get):
        _set_workspaces("W1", "W2")
        mock_get.return_value = {"ok": True, "incidents": []}
        server.incident_list(category="dependency-steering", repo_url="r")
        query = _query(mock_get)
        self.assertEqual(query["workspace_id"], "W1,W2")
        self.assertEqual(query["category"], "dependency-steering")
        self.assertEqual(query["repo_url"], "r")

    @patch.object(server, "_tracker_get")
    def test_dates_are_widened_to_whole_days(self, mock_get):
        mock_get.return_value = {"ok": True}
        server.incident_list(since="2026-12-01", until="2026-12-07")
        query = _query(mock_get)
        self.assertEqual(query["since"], "2026-12-01T00:00:00Z")
        self.assertEqual(query["until"], "2026-12-07T23:59:59Z")

    @patch.object(server, "_tracker_get")
    def test_bad_filters_are_refused(self, mock_get):
        self.assertFalse(server.incident_list(category="spam")["ok"])
        self.assertFalse(server.incident_list(since="last week")["ok"])
        self.assertFalse(server.incident_list(since="2026-02-31")["ok"])
        self.assertFalse(server.incident_summary(until="2026-99-99T99:99:99Z")["ok"])
        self.assertFalse(server.incident_list(limit=0)["ok"])
        self.assertFalse(server.incident_summary(source_kind="email")["ok"])
        self.assertFalse(server.incident_summary(days=-1)["ok"])
        mock_get.assert_not_called()

    @patch.object(server, "_tracker_get")
    def test_summary_days_sets_the_window_start(self, mock_get):
        mock_get.return_value = {"ok": True, "summary": {}}
        server.incident_summary(days=7)
        self.assertTrue(mock_get.call_args.args[0].startswith("/v1/incidents/summary?"))
        self.assertRegex(_query(mock_get)["since"], r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")

    @patch.object(server, "_tracker_get")
    def test_summary_explicit_since_wins_over_days(self, mock_get):
        mock_get.return_value = {"ok": True, "summary": {}}
        server.incident_summary(days=7, since="2026-01-01")
        self.assertEqual(_query(mock_get)["since"], "2026-01-01T00:00:00Z")

    def test_read_scope_is_required(self):
        server._set_scopes(["write"])
        with self.assertRaises(PermissionError):
            server.incident_summary()


def _tracker_incidents():
    """Return the tracker's incident store module, loaded from its source
    file under a private module name so it cannot collide with a manager
    module."""
    tracker_dir = os.path.abspath(os.path.join(_MANAGER_DIR, os.pardir, os.pardir, "tracker"))
    sys.path.insert(0, tracker_dir)
    try:
        spec = importlib.util.spec_from_file_location(
            "_tracker_incidents_for_parity", os.path.join(tracker_dir, "incidents.py"))
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
    finally:
        sys.path.remove(tracker_dir)
    return module


class TestRepositoryKeyParity(unittest.TestCase):
    """The manager's repository identity must match the incident store's,
    or the agent repository check and the store's keying would disagree."""

    _URLS = (
        "git@github.com:o/r.git", "git@github.com:o/r", "https://github.com/o/r",
        "https://github.com/o/r.git/", "github.com/o/r", "ssh://git@github.com:22/o/r.git",
        "HTTPS://user@GitHub.com/o/r", "  git@example:o/r.git  ", "", None,
        "file:///srv/repos/r.git", "host:o/r/", "https://host:8443/o/r.git",
    )

    def test_manager_and_store_normalize_alike(self):
        normalize_repo_url = _tracker_incidents().normalize_repo_url
        for url in self._URLS:
            self.assertEqual(incident_tools._repository_key(url),
                             normalize_repo_url(url), repr(url))



class TestVendorLabelParity(unittest.TestCase):
    """The manager declines an attribution report by the same vendor-label
    pattern the incident store applies, so the two never disagree about what
    is an incident."""

    def test_manager_and_store_share_the_vendor_label_pattern(self):
        store_pattern = _tracker_incidents().VENDOR_LABEL
        self.assertEqual(incident_tools.VENDOR_LABEL.pattern, store_pattern.pattern)
        self.assertEqual(incident_tools.VENDOR_LABEL.flags, store_pattern.flags)


if __name__ == "__main__":
    unittest.main()
