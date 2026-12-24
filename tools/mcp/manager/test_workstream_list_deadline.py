"""Tests for how an enriched workstream listing is bounded in time.

An enriched listing (``include_pull_request_state`` / ``include_lifecycle``)
makes the controller ask GitHub about every listed branch. It is given a longer
client timeout than the default, and it tells the controller a deadline inside
that timeout, so the controller answers with what it knows rather than being
abandoned. A request that does time out reports itself as a timeout rather than
as a generic internal error. Kept beside ``test_workstream_tools.py``, which is
near the 1600-line Python file cap.
"""

import http.server
import os
import sys
import threading
import time
import unittest
from urllib.error import URLError
from urllib.parse import parse_qs, urlparse
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import controller_client  # noqa: E402
import workstream_tools  # noqa: E402


class TestEnrichedListingDeadline(unittest.TestCase):
    """An enriched listing names a deadline below its own, longer, timeout."""

    def setUp(self):
        _grant_all_scopes()

    def _query(self, mock_get) -> dict:
        return parse_qs(urlparse(mock_get.call_args[0][0]).query)

    @patch.object(server, "_controller_get", return_value=[])
    def test_lifecycle_listing_gets_a_longer_timeout_and_a_deadline_inside_it(self, mock_get):
        server.workstream_list(archived=True, lifecycle="idle")
        timeout = mock_get.call_args.kwargs["timeout"]
        deadline_ms = int(self._query(mock_get)["enrichmentDeadlineMs"][0])
        self.assertGreater(timeout, 10, "longer than the default client timeout")
        self.assertLess(deadline_ms, timeout * 1000, "the controller answers before the client gives up")

    @patch.object(server, "_controller_get", return_value=[])
    def test_pull_request_state_listing_is_bounded_too(self, mock_get):
        server.workstream_list(include_pull_request_state=True)
        self.assertEqual(workstream_tools._ENRICHED_LISTING_TIMEOUT_S,
                         mock_get.call_args.kwargs["timeout"])
        self.assertIn("enrichmentDeadlineMs", self._query(mock_get))

    @patch.object(server, "_controller_get", return_value=[])
    def test_plain_listing_keeps_the_default_timeout_and_names_no_deadline(self, mock_get):
        server.workstream_list(include_status=True)
        self.assertNotIn("timeout", mock_get.call_args.kwargs)
        self.assertNotIn("enrichmentDeadlineMs", mock_get.call_args[0][0])

    @patch.object(server, "_controller_get")
    def test_entry_without_pr_count_is_passed_through_as_unknown(self, mock_get):
        mock_get.return_value = [
            {"workstreamId": "a", "prCount": 0, "lifecycle": "idle"},
            {"workstreamId": "b", "lifecycle": "unknown"},
        ]
        result = server.workstream_list(include_pull_request_state=True, include_lifecycle=True)
        unresolved = result["workstreams"][1]
        self.assertNotIn("prCount", unresolved, "an unresolved entry is never given a count")
        self.assertEqual("unknown", unresolved["lifecycle"])


class _SlowController(http.server.BaseHTTPRequestHandler):
    """Answers every GET only after the client's read timeout has passed."""

    def do_GET(self):  # noqa: N802 - the name http.server dispatches to
        time.sleep(2.0)
        try:
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"[]")
        except OSError:
            pass

    def log_message(self, *args):
        pass


class TestControllerTimeoutIsReportedAsATimeout(unittest.TestCase):
    """A read timeout used to fall into the generic branch of ``_controller_get``."""

    def test_slow_controller_reports_a_timeout_not_an_internal_error(self):
        httpd = http.server.HTTPServer(("127.0.0.1", 0), _SlowController)
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        try:
            url = f"http://127.0.0.1:{httpd.server_port}"
            with patch.object(controller_client, "CONTROLLER_URL", url):
                result = controller_client._controller_get(
                    "/api/workstreams?includeLifecycle=true", timeout=0.5)
        finally:
            httpd.shutdown()
            httpd.server_close()
        self.assertFalse(result["ok"])
        self.assertTrue(result.get("timed_out"))
        self.assertIn("timed out", result["error"])
        self.assertIn("/api/workstreams", result["error"])
        self.assertNotIn("Internal error", result["error"])

    @patch("server.urlopen", side_effect=URLError(TimeoutError("timed out")))
    def test_connect_timeout_is_reported_as_a_timeout(self, _mock):
        result = controller_client._controller_get("/api/workstreams", timeout=3)
        self.assertTrue(result.get("timed_out"))
        self.assertIn("within 3 s", result["error"])

    @patch("server.urlopen", side_effect=TimeoutError("timed out"))
    def test_post_read_timeout_is_reported_as_a_timeout(self, _mock):
        result = controller_client._controller_post("/api/submit", {}, timeout=4)
        self.assertTrue(result.get("timed_out"))
        self.assertIn("POST /api/submit", result["error"])

    @patch("server.urlopen", side_effect=URLError("Connection refused"))
    def test_unreachable_controller_is_still_reported_as_unreachable(self, _mock):
        result = controller_client._controller_get("/api/workstreams")
        self.assertNotIn("timed_out", result)
        self.assertIn("unreachable", result["error"])


if __name__ == "__main__":
    unittest.main()
